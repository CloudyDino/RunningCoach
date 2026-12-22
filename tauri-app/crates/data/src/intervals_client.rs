//! The only HTTP client for intervals.icu (`IntervalsClient.kt`).
//!
//! Kotlin's `suspend` functions become `async fn`s. The engine is always supplied by the caller as
//! `Box<dyn Transport>` (its method returns a boxed future — an RPITIT method is not dyn-compatible);
//! the retry wait is an injected `delay` closure so tests record backoff without sleeping; the
//! logger and the two per-target platform constants are injected too (Kotlin reads the `expect
//! val`s directly). Deviations, all recorded in DECISIONS batch 37:
//!
//! - Kotlin's `findExisting` suspend closure cannot be a Rust async closure (three probes fail: the
//!   returned future cannot outlive the captured client), so the duplicate check is a
//!   `DuplicateCheck` trait object instead.
//! - `segment`'s `require` is an [`IntervalsApiException`] with no request (empty method and path),
//!   returned before anything is sent: a panic would abort the Wasm module (review A9).
//! - Write bodies are encoded eagerly (`serde_json::to_string`); a body the DTOs refuse to encode
//!   (a non-finite number, where Kotlin throws a `SerializationException`) is an
//!   [`IntervalsApiException`] before anything is sent, not a panic.
//! - Kotlin's `LocalDate` parameters are ISO-8601 `&str`s: the data crate adds no date dependency,
//!   and the wire value is `toString()` either way. `create_availability_event`'s first-day
//!   `LocalDate.parse` validation is likewise dropped (untested edge).
//! - `StateFlow<ConnectionStatus>` becomes `Arc<Mutex<ConnectionStatus>>` with a [`status`](
//!   IntervalsClient::status) reader, so the client is `Send + Sync` for Tauri (review A2); the `statusClient` test's `lateinit`-capturing delay closure
//!   becomes a shared cell passed to the private `with_status` constructor.
//! - `jsonLocation`'s message parsing lives in [`decode`](crate::decode): a [`ParseFailure`]
//!   already carries the JSON path or the Kotlin simple name, so the client never reads a message
//!   and the `JSON input:` marker and `at path:` regex have no Rust counterpart.
//! - Kotlin's default arguments (`pageLimit`, `categories`, `existing`) are explicit parameters;
//!   `ACTIVITY_PAGE_LIMIT` is `pub` so callers can pass it.

use std::collections::BTreeSet;
use std::sync::{Arc, Mutex, PoisonError};

use serde::Serialize;
use serde_json::Value;

use crate::decode::{decode_str, decode_with_path, ParseFailure};
use crate::dtos::{
    ActivityDetailDto, ActivityDto, ApplyPlanDto, AthleteDto, AvailabilityEventDto, EventDto,
    EventUpdateDto, FolderCreateDto, FolderDto, SportSettingsDto, SportSettingsUpdateDto,
    TrainingPlanDto, WellnessDto, WorkoutCreateDto, WorkoutDto, WorkoutUpdateDto,
};
use crate::intervals_api_exception::IntervalsApiException;
use crate::intervals_auth::{ApiCredentials, ConnectionStatus, OAuthTokenResponse};
use crate::maybe_send::{BoxFuture, SharedFn};
use crate::transport_platform::{
    encode_url_path_part, oauth_encode, Platform, Transport, TransportBody, TransportFailure,
    TransportRequest,
};

/// The intervals.icu API root every request is built on.
pub const BASE_URL: &str = "https://intervals.icu/api/v1";
/// A request is sent this many times before its failure is reported.
pub const MAX_ATTEMPTS: usize = 5;
/// Kotlin's `getActivities` default page size; Rust has no default arguments, so callers pass it.
pub const ACTIVITY_PAGE_LIMIT: i32 = 200;
const ACTIVITY_DETAIL_CHUNK: usize = 40;
const RETRY_BACKOFF_MILLIS: u64 = 2000;
const API_KEY_FIELD: &str = "icu_api_key";
const RECALC_HR_ZONES: &str = "recalcHrZones";
const RETRYABLE_STATUSES: [i32; 5] = [429, 500, 502, 503, 504];
/// `YYYY-MM-DD` prefix of a `start_date_local` timestamp.
const DATE_LENGTH: usize = 10;

/// The body of a request: the OAuth form (sent without an Authorization header) or an encoded
/// JSON document. Kotlin keeps the JSON encoding lazy; the mirror encodes eagerly (module doc).
enum RequestBody {
    Form(String),
    Json(String),
}

/// The outcome of one [`IntervalsClient::send`]: a response, or a failure carrying the last HTTP
/// status and the transport cause. `summary` is what the log line and the exception messages quote.
pub(crate) enum Outcome {
    Success {
        status: i32,
        body: String,
    },
    Failure {
        status: Option<i32>,
        cause: Option<TransportFailure>,
    },
}

impl Outcome {
    fn summary(&self) -> String {
        match self {
            Self::Success { status, .. } => status.to_string(),
            Self::Failure { status, cause } => match cause {
                Some(cause) => cause.summary(),
                None => format!(
                    "HTTP {}",
                    status.map_or_else(|| "null".to_string(), |status| status.to_string())
                ),
            },
        }
    }

    fn status(&self) -> Option<i32> {
        match self {
            Self::Success { status, .. } => Some(*status),
            Self::Failure { status, .. } => *status,
        }
    }

    fn cause(&self) -> Option<&TransportFailure> {
        match self {
            Self::Success { .. } => None,
            Self::Failure { cause, .. } => cause.as_ref(),
        }
    }

    fn retryable(&self) -> bool {
        match self {
            Self::Success { .. } => false,
            Self::Failure { status, .. } => {
                status.is_none_or(|status| RETRYABLE_STATUSES.contains(&status))
            }
        }
    }

    fn to_exception(&self, method: &str, path: &str, verb: &str) -> IntervalsApiException {
        let cause = self.cause().cloned();
        IntervalsApiException::new(
            method.to_string(),
            path.to_string(),
            self.status(),
            format!("{method} {path} {verb}: {}", self.summary()),
            cause.map(|cause| Box::new(cause) as crate::maybe_send::DynError),
            false,
        )
    }
}

/// The duplicate check a create's retry runs after its backoff (Kotlin's `findExisting` suspend
/// closure, which cannot be a Rust async closure — module doc). `find` re-lists and returns the
/// record that stands in for the failed POST, or `None` to re-send it.
pub(crate) trait DuplicateCheck<R>: crate::maybe_send::MaybeSync {
    fn find<'a>(
        &'a self,
        client: &'a IntervalsClient,
        failure: &'a Outcome,
    ) -> BoxFuture<'a, Result<Option<R>, IntervalsApiException>>;
}

/// The injected retry wait: Kotlin's `delay: suspend (Long) -> Unit`, boxed so tests can record
/// backoff without sleeping (the client's `delay` seam). `Send + Sync`, as is its future, on native
/// targets (`maybe_send`).
pub type RetryDelay = Box<SharedFn<u64, BoxFuture<'static, ()>>>;

/// The injected logger, `Send + Sync` on native targets.
pub type Logger = Box<SharedFn<String, ()>>;

/// The only HTTP client for intervals.icu. The engine is always supplied by the caller; tests use
/// a fake. The injected `delay` lets tests record retry backoff without sleeping.
pub struct IntervalsClient {
    transport: Box<dyn Transport>,
    oauth: bool,
    authorization: String,
    base_url: String,
    delay: RetryDelay,
    logger: Logger,
    platform: Box<dyn Platform>,
    status: Arc<Mutex<ConnectionStatus>>,
}

impl IntervalsClient {
    /// Kotlin's constructor; the platform constants are injected rather than read from the
    /// `expect val`s (module doc).
    pub fn new(
        transport: Box<dyn Transport>,
        credentials: ApiCredentials,
        base_url: String,
        delay: RetryDelay,
        logger: Logger,
        platform: Box<dyn Platform>,
    ) -> Self {
        Self::with_status(
            transport,
            credentials,
            base_url,
            delay,
            logger,
            platform,
            Arc::new(Mutex::new(ConnectionStatus::Unknown)),
        )
    }

    /// Builds the client around a status cell the caller also holds, so a `delay` closure can
    /// record [`ConnectionStatus`] while the client waits (the `statusClient` test's
    /// `lateinit`-capturing closure).
    #[allow(clippy::too_many_arguments)]
    fn with_status(
        transport: Box<dyn Transport>,
        credentials: ApiCredentials,
        base_url: String,
        delay: RetryDelay,
        logger: Logger,
        platform: Box<dyn Platform>,
        status: Arc<Mutex<ConnectionStatus>>,
    ) -> Self {
        Self {
            oauth: credentials.oauth,
            authorization: credentials.authorization_header(),
            transport,
            base_url,
            delay,
            logger,
            platform,
            status,
        }
    }

    /// The outcome of the last request to finish, or a pending retry; concurrent requests
    /// overwrite it in turn.
    pub fn status(&self) -> ConnectionStatus {
        *self.status.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn set_status(&self, status: ConnectionStatus) {
        *self.status.lock().unwrap_or_else(PoisonError::into_inner) = status;
    }

    /// Exchanges a single-use code exactly once; a failed exchange cannot safely be retried.
    pub async fn exchange_oauth_code(
        &self,
        client_id: &str,
        code: &str,
        verifier: &str,
    ) -> Result<OAuthTokenResponse, IntervalsApiException> {
        let body = RequestBody::Form(format!(
            "client_id={}&code={}&code_verifier={}",
            oauth_encode(client_id),
            oauth_encode(code),
            oauth_encode(verifier),
        ));
        let path = "/oauth/token";
        match self.send("POST", path, &[], Some(&body)).await {
            Outcome::Success { status, body } => {
                Self::parse_or_throw("POST", path, status, body, |body| {
                    let token: OAuthTokenResponse = decode_str(&body)?;
                    if !(token.token_type.eq_ignore_ascii_case("Bearer")
                        && !token.access_token.trim().is_empty())
                    {
                        return Err(ParseFailure::NoPath("IllegalArgumentException"));
                    }
                    if token.athlete.id.trim().is_empty() {
                        return Err(ParseFailure::NoPath("IllegalArgumentException"));
                    }
                    Ok(token)
                })
            }
            failure => Err(failure.to_exception("POST", path, "failed")),
        }
    }

    /// Revokes the currently authenticated OAuth grant.
    pub async fn revoke_oauth(&self) -> Result<(), IntervalsApiException> {
        let path = "/disconnect-app";
        match self.send("DELETE", path, &[], None).await {
            Outcome::Success { .. } => Ok(()),
            failure => {
                if failure.status() != Some(401) {
                    Err(failure.to_exception("DELETE", path, "failed"))
                } else {
                    Ok(())
                }
            }
        }
    }

    /// Fetches an athlete profile; the server's `icu_api_key` is removed before the profile is
    /// decoded.
    pub async fn get_athlete(&self, athlete_id: &str) -> Result<AthleteDto, IntervalsApiException> {
        self.get(
            &format!("/athlete/{}", segment(athlete_id)?),
            vec![],
            |body| {
                let value: Value = serde_json::from_str(&body)
                    .map_err(|_| ParseFailure::NoPath("JsonDecodingException"))?;
                let mut profile = value
                    .as_object()
                    .ok_or(ParseFailure::NoPath("IllegalArgumentException"))?
                    .clone();
                profile.remove(API_KEY_FIELD);
                decode_with_path(&Value::Object(profile))
            },
        )
        .await
    }

    /// Fetches every activity between `oldest` and `newest`, newest first, paging backwards with
    /// `newest` set to the oldest `start_date_local` of the previous page; an activity seen on two
    /// pages is returned once.
    pub async fn get_activities(
        &self,
        athlete_id: &str,
        oldest: &str,
        newest: &str,
        page_limit: i32,
    ) -> Result<Vec<ActivityDto>, IntervalsApiException> {
        let mut activities: Vec<ActivityDto> = Vec::new();
        let mut seen: BTreeSet<String> = BTreeSet::new();
        let mut cursor = newest.to_string();
        loop {
            let page: Vec<ActivityDto> = self
                .get(
                    &format!("/athlete/{}/activities", segment(athlete_id)?),
                    vec![
                        ("oldest".to_string(), oldest.to_string()),
                        ("newest".to_string(), cursor.clone()),
                        ("limit".to_string(), page_limit.to_string()),
                    ],
                    |body| decode_str(&body),
                )
                .await?;
            let mut added = 0;
            for activity in &page {
                if !seen.contains(&activity.id) {
                    seen.insert(activity.id.clone());
                    activities.push(activity.clone());
                    added += 1;
                }
            }
            // A full page of already-seen activities means the cursor cannot move further back.
            if (page.len() as i32) < page_limit || added == 0 {
                return Ok(activities);
            }
            if let Some(oldest_start) = page
                .iter()
                .map(|activity| activity.start_date_local.as_str())
                .min()
            {
                cursor = oldest_start.to_string();
            }
        }
    }

    /// Fetches activities with their recorded intervals, `ACTIVITY_DETAIL_CHUNK` ids per request.
    pub async fn get_activity_details(
        &self,
        athlete_id: &str,
        activity_ids: &[String],
    ) -> Result<Vec<ActivityDetailDto>, IntervalsApiException> {
        let mut details: Vec<ActivityDetailDto> = Vec::new();
        for chunk in activity_ids.chunks(ACTIVITY_DETAIL_CHUNK) {
            let ids = chunk
                .iter()
                .map(|id| segment(id))
                .collect::<Result<Vec<String>, _>>()?;
            let path = format!(
                "/athlete/{}/activities/{}",
                segment(athlete_id)?,
                ids.join(",")
            );
            let page: Vec<ActivityDetailDto> = self
                .get(
                    &path,
                    vec![("intervals".to_string(), "true".to_string())],
                    |body| decode_str(&body),
                )
                .await?;
            details.extend(page);
        }
        Ok(details)
    }

    /// Fetches the wellness records between `oldest` and `newest`.
    pub async fn get_wellness(
        &self,
        athlete_id: &str,
        oldest: &str,
        newest: &str,
    ) -> Result<Vec<WellnessDto>, IntervalsApiException> {
        self.get(
            &format!("/athlete/{}/wellness", segment(athlete_id)?),
            vec![
                ("oldest".to_string(), oldest.to_string()),
                ("newest".to_string(), newest.to_string()),
            ],
            |body| {
                let values: Vec<Value> = decode_str(&body)?;
                let mut records = Vec::with_capacity(values.len());
                for value in values {
                    if !value.is_object() {
                        return Err(ParseFailure::NoPath("IllegalArgumentException"));
                    }
                    records.push(WellnessDto::from_json(value.as_object().unwrap())?);
                }
                Ok(records)
            },
        )
        .await
    }

    /// Fetches the calendar events between `oldest` and `newest`.
    pub async fn get_events(
        &self,
        athlete_id: &str,
        oldest: &str,
        newest: &str,
        categories: &BTreeSet<String>,
    ) -> Result<Vec<EventDto>, IntervalsApiException> {
        let mut query = vec![
            ("oldest".to_string(), oldest.to_string()),
            ("newest".to_string(), newest.to_string()),
        ];
        if !categories.is_empty() {
            // A `BTreeSet` iterates in sorted order, as Kotlin's `categories.sorted()` does.
            let sorted: Vec<String> = categories.iter().cloned().collect();
            query.push(("category".to_string(), sorted.join(",")));
        }
        let events: Vec<EventDto> = self
            .get(
                &format!("/athlete/{}/events", segment(athlete_id)?),
                query,
                |body| decode_str(&body),
            )
            .await?;
        Ok(events
            .into_iter()
            .filter(|event| categories.is_empty() || categories.contains(&event.category))
            .collect())
    }

    /// Fetches the applied plan, using the profile zone when the plan response omits it.
    pub async fn get_training_plan(
        &self,
        athlete_id: &str,
    ) -> Result<TrainingPlanDto, IntervalsApiException> {
        let mut plan: TrainingPlanDto = self
            .get(
                &format!("/athlete/{}/training-plan", segment(athlete_id)?),
                vec![],
                |body| decode_str(&body),
            )
            .await?;
        if let Some(zone) = &plan.timezone {
            if !zone.trim().is_empty() {
                return Ok(plan);
            }
        }
        let profile_zone = match self.get_athlete(athlete_id).await {
            Ok(profile) => profile.timezone,
            Err(error) => {
                (self.logger)(format!(
                    "Could not read athlete profile time zone: {}",
                    error
                        .status
                        .map_or_else(|| "network error".to_string(), |status| status.to_string())
                ));
                None
            }
        };
        plan.timezone = profile_zone.filter(|zone| !zone.trim().is_empty());
        Ok(plan)
    }

    /// Fetches every sport-settings record of `athleteId`.
    pub async fn get_sport_settings(
        &self,
        athlete_id: &str,
    ) -> Result<Vec<SportSettingsDto>, IntervalsApiException> {
        self.get(
            &format!("/athlete/{}/sport-settings", segment(athlete_id)?),
            vec![],
            |body| decode_str(&body),
        )
        .await
    }

    /// Fetches the workout library folders and plans owned by `ownerId`.
    pub async fn get_folders(
        &self,
        owner_id: &str,
    ) -> Result<Vec<FolderDto>, IntervalsApiException> {
        self.get(
            &format!("/athlete/{}/folders", segment(owner_id)?),
            vec![],
            |body| decode_str(&body),
        )
        .await
    }

    /// Reads every field of each folder without discarding fields unknown to [`FolderDto`].
    pub async fn get_folder_documents(
        &self,
        owner_id: &str,
    ) -> Result<Vec<Value>, IntervalsApiException> {
        self.get(
            &format!("/athlete/{}/folders", segment(owner_id)?),
            vec![],
            |body| {
                let values: Vec<Value> = decode_str(&body)?;
                let mut documents = Vec::with_capacity(values.len());
                for value in values {
                    if !value.is_object() {
                        return Err(ParseFailure::NoPath("IllegalArgumentException"));
                    }
                    documents.push(value);
                }
                Ok(documents)
            },
        )
        .await
    }

    /// Fetches the workouts of one folder, sorted by id (creation order).
    pub async fn get_workouts(
        &self,
        owner_id: &str,
        folder_id: i64,
    ) -> Result<Vec<WorkoutDto>, IntervalsApiException> {
        let mut workouts: Vec<WorkoutDto> = self
            .get(
                &format!("/athlete/{}/workouts", segment(owner_id)?),
                vec![("folderId".to_string(), folder_id.to_string())],
                |body| decode_str(&body),
            )
            .await?;
        // The endpoint has returned workouts from other folders despite the filter.
        workouts.retain(|workout| workout.folder_id == Some(folder_id));
        workouts.sort_by_key(|workout| workout.id);
        Ok(workouts)
    }

    /// Creates a folder under `ownerId`; a transiently failed POST is re-sent only if no folder of
    /// the same name exists.
    pub async fn create_folder(
        &self,
        owner_id: &str,
        body: &FolderCreateDto,
    ) -> Result<FolderDto, IntervalsApiException> {
        let check = FolderCheck {
            owner_id,
            name: &body.name,
        };
        self.post_with_duplicate_check(
            &format!("/athlete/{}/folders", segment(owner_id)?),
            body,
            check,
        )
        .await
    }

    /// Writes a complete folder document once; callers must retain and verify its unedited fields.
    pub async fn update_folder_document(
        &self,
        owner_id: &str,
        folder_id: i64,
        body: &Value,
    ) -> Result<Value, IntervalsApiException> {
        self.put(
            &format!("/athlete/{}/folders/{folder_id}", segment(owner_id)?),
            body,
            vec![],
            false,
            |body| decode_str(&body),
        )
        .await
    }

    /// Creates a workout under `ownerId`; a transiently failed POST is re-sent only if the folder
    /// holds no workout with the same day and name.
    pub async fn create_workout(
        &self,
        owner_id: &str,
        body: &WorkoutCreateDto,
    ) -> Result<WorkoutDto, IntervalsApiException> {
        let check = WorkoutCheck {
            owner_id,
            folder_id: body.folder_id,
            day: body.day,
            name: &body.name,
        };
        self.post_with_duplicate_check(
            &format!("/athlete/{}/workouts", segment(owner_id)?),
            body,
            check,
        )
        .await
    }

    /// Replaces the name and description of a workout owned by `ownerId`, and its day when the body
    /// carries one.
    pub async fn update_workout(
        &self,
        owner_id: &str,
        workout_id: i64,
        body: &WorkoutUpdateDto,
    ) -> Result<WorkoutDto, IntervalsApiException> {
        self.put(
            &format!("/athlete/{}/workouts/{workout_id}", segment(owner_id)?),
            body,
            vec![],
            true,
            |body| decode_str(&body),
        )
        .await
    }

    /// Changes the fields `body` carries of `athleteId`'s calendar event `eventId` alone. Desktop
    /// retries target the same event; a browser never automatically replays an uncertain write.
    pub async fn update_event(
        &self,
        athlete_id: &str,
        event_id: i64,
        body: &EventUpdateDto,
    ) -> Result<EventDto, IntervalsApiException> {
        self.put(
            &format!("/athlete/{}/events/{event_id}", segment(athlete_id)?),
            body,
            vec![],
            true,
            |body| decode_str(&body),
        )
        .await
    }

    /// Creates a sick, injured or holiday event, the only categories `body` can carry, on
    /// `athleteId`'s calendar, with no query; a transiently failed POST is re-sent only if no event
    /// starting on its first day holds every field `body` sends (category, dates, name,
    /// availability, cap and description, a blank one as none) other than the events `existing`
    /// names, which were there before the POST, so one of those never stands in for it (SEC-1,
    /// COR-4).
    pub async fn create_availability_event(
        &self,
        athlete_id: &str,
        body: &AvailabilityEventDto,
        existing: &BTreeSet<i64>,
    ) -> Result<EventDto, IntervalsApiException> {
        let check = AvailabilityCheck {
            athlete_id,
            body,
            existing,
        };
        self.post_with_duplicate_check(
            &format!("/athlete/{}/events", segment(athlete_id)?),
            body,
            check,
        )
        .await
    }

    /// Replaces the fields `body` carries of `athleteId`'s sick, injured or holiday event
    /// `eventId` alone, a category among them: no query is sent. A browser never automatically
    /// replays an uncertain write.
    pub async fn update_availability_event(
        &self,
        athlete_id: &str,
        event_id: i64,
        body: &AvailabilityEventDto,
    ) -> Result<EventDto, IntervalsApiException> {
        self.put(
            &format!("/athlete/{}/events/{event_id}", segment(athlete_id)?),
            body,
            vec![],
            true,
            |body| decode_str(&body),
        )
        .await
    }

    /// Applies the plan folder `folderId` to `athleteId`'s calendar from `startDate`.
    pub async fn apply_training_plan(
        &self,
        athlete_id: &str,
        folder_id: i64,
        start_date: &str,
    ) -> Result<TrainingPlanDto, IntervalsApiException> {
        let body = ApplyPlanDto {
            training_plan_id: folder_id,
            training_plan_start_date: start_date.to_string(),
        };
        self.put(
            &format!("/athlete/{}/training-plan", segment(athlete_id)?),
            &body,
            vec![],
            true,
            |body| decode_str(&body),
        )
        .await
    }

    /// Sets the threshold pace, in m/s, of `athleteId`'s sport-settings record `settingsId` and
    /// nothing else; the HR zones are not recalculated.
    pub async fn update_sport_settings(
        &self,
        athlete_id: &str,
        settings_id: i64,
        threshold_pace_mps: f64,
    ) -> Result<SportSettingsDto, IntervalsApiException> {
        let body = SportSettingsUpdateDto {
            threshold_pace: threshold_pace_mps,
        };
        self.put(
            &format!(
                "/athlete/{}/sport-settings/{settings_id}",
                segment(athlete_id)?
            ),
            &body,
            vec![(RECALC_HR_ZONES.to_string(), "false".to_string())],
            true,
            |body| decode_str(&body),
        )
        .await
    }

    /// Deletes `athleteId`'s calendar event `eventId` alone: no query is sent, so the endpoint's
    /// options that also delete the events added with it stay off, and a retry can only delete that
    /// same event again.
    pub async fn delete_event(
        &self,
        athlete_id: &str,
        event_id: i64,
    ) -> Result<(), IntervalsApiException> {
        self.with_retry(
            "DELETE",
            &format!("/athlete/{}/events/{event_id}", segment(athlete_id)?),
            vec![],
            None,
            |_| Ok(()),
            true,
            None,
        )
        .await
    }

    /// Deletes the workout `workoutId` of `ownerId`'s library alone: no query is sent, so the
    /// endpoint's option that also deletes other workouts stays off, and a retry can only delete
    /// that same workout again.
    pub async fn delete_workout(
        &self,
        owner_id: &str,
        workout_id: i64,
    ) -> Result<(), IntervalsApiException> {
        self.with_retry(
            "DELETE",
            &format!("/athlete/{}/workouts/{workout_id}", segment(owner_id)?),
            vec![],
            None,
            |_| Ok(()),
            true,
            None,
        )
        .await
    }

    async fn get<R, P>(
        &self,
        path: &str,
        query: Vec<(String, String)>,
        parse: P,
    ) -> Result<R, IntervalsApiException>
    where
        P: Fn(String) -> Result<R, ParseFailure>,
    {
        self.with_retry("GET", path, query, None, parse, true, None)
            .await
    }

    async fn put<R, B, P>(
        &self,
        path: &str,
        body: &B,
        query: Vec<(String, String)>,
        allow_replay: bool,
        parse: P,
    ) -> Result<R, IntervalsApiException>
    where
        B: Serialize,
        P: Fn(String) -> Result<R, ParseFailure>,
    {
        let text = encode_body("PUT", path, body)?;
        self.with_retry(
            "PUT",
            path,
            query,
            Some(RequestBody::Json(text)),
            parse,
            allow_replay,
            None,
        )
        .await
    }

    /// On desktop, POSTs `body` up to [`MAX_ATTEMPTS`] times, re-listing after every retryable
    /// failure. In a browser an uncertain POST is never retried here: even a negative re-list
    /// cannot prove the original has stopped running.
    async fn post_with_duplicate_check<R, B, C>(
        &self,
        path: &str,
        body: &B,
        check: C,
    ) -> Result<R, IntervalsApiException>
    where
        B: Serialize,
        C: DuplicateCheck<R>,
        R: serde::de::DeserializeOwned,
    {
        let text = encode_body("POST", path, body)?;
        self.with_retry(
            "POST",
            path,
            vec![],
            Some(RequestBody::Json(text)),
            |body| decode_str(&body),
            true,
            Some(&check),
        )
        .await
    }

    /// Sends a request up to [`MAX_ATTEMPTS`] times, retrying 429/5xx statuses and transport
    /// failures with a linear backoff, and returns `parse` applied to the first successful response
    /// body. On desktop `find_existing` runs after each create's backoff and may prevent a replay.
    /// On the browser, a failed or unreadable write is reported as uncertain without a duplicate
    /// check or retry. A caller can also disable replay for a whole-document PUT, whose stale
    /// contents could overwrite an outside edit. Every response sets CONNECTED, each retry wait
    /// RECONNECTING, and a network failure with no retry left OFFLINE.
    #[allow(clippy::too_many_arguments)]
    async fn with_retry<R>(
        &self,
        method: &'static str,
        path: &str,
        query: Vec<(String, String)>,
        body: Option<RequestBody>,
        parse: impl Fn(String) -> Result<R, ParseFailure>,
        allow_replay: bool,
        find_existing: Option<&dyn DuplicateCheck<R>>,
    ) -> Result<R, IntervalsApiException> {
        let uncertain_write =
            (!self.platform.replay_uncertain_writes() || !allow_replay) && method != "GET";
        let mut attempt = 1;
        loop {
            let outcome = self.send(method, path, &query, body.as_ref()).await;
            if !matches!(&outcome, Outcome::Failure { cause: Some(_), .. }) {
                self.set_status(ConnectionStatus::Connected);
            }
            let failure = match outcome {
                Outcome::Success { status, body } => {
                    match Self::parse_or_throw(method, path, status, body, parse) {
                        Ok(value) => return Ok(value),
                        Err(error) => {
                            if !uncertain_write {
                                return Err(error);
                            }
                            return Err(IntervalsApiException::new(
                                method.to_string(),
                                path.to_string(),
                                Some(status),
                                format!("{method} {path} has an uncertain outcome because its response was unreadable; check intervals.icu before retrying"),
                                Some(Box::new(error)),
                                true,
                            ));
                        }
                    }
                }
                failure => failure,
            };
            if uncertain_write {
                let cause = failure.cause().cloned();
                if cause.is_some() {
                    self.set_status(ConnectionStatus::Offline);
                }
                return Err(IntervalsApiException::new(
                    method.to_string(),
                    path.to_string(),
                    failure.status(),
                    format!("{method} {path} has an uncertain outcome ({}); check intervals.icu before retrying", failure.summary()),
                    cause.map(|cause| Box::new(cause) as crate::maybe_send::DynError),
                    true,
                ));
            }
            if !failure.retryable() {
                if self.oauth && failure.status() == Some(403) && path.starts_with("/athlete/") {
                    return Err(IntervalsApiException::new(
                        method.to_string(),
                        path.to_string(),
                        Some(403),
                        format!("{method} {path} was forbidden (HTTP 403). A coached athlete may need to allow their coach's apps in intervals.icu Settings → Apps."),
                        None,
                        false,
                    ));
                }
                return Err(failure.to_exception(method, path, "failed"));
            }
            if attempt < MAX_ATTEMPTS || find_existing.is_some() {
                self.set_status(ConnectionStatus::Reconnecting);
                (self.delay)(RETRY_BACKOFF_MILLIS * attempt as u64).await;
                if let Some(check) = find_existing {
                    match check.find(self, &failure).await {
                        Ok(Some(existing)) => return Ok(existing),
                        Ok(None) => {}
                        Err(inner) => {
                            return Err(IntervalsApiException::new(
                                method.to_string(),
                                path.to_string(),
                                failure.status(),
                                format!(
                                    "{method} {path} failed: {}; duplicate check failed: {}",
                                    failure.summary(),
                                    inner.message
                                ),
                                Some(Box::new(inner)),
                                false,
                            ));
                        }
                    }
                }
            }
            if attempt == MAX_ATTEMPTS {
                if failure.cause().is_some() {
                    self.set_status(ConnectionStatus::Offline);
                }
                return Err(failure.to_exception(
                    method,
                    path,
                    &format!("failed after {MAX_ATTEMPTS} attempts"),
                ));
            }
            attempt += 1;
        }
    }

    /// Applies `parse`; a failure names only the JSON location that failed, never the exception's
    /// message text or cause, which can quote the body (and so a key).
    fn parse_or_throw<R>(
        method: &str,
        path: &str,
        status: i32,
        body: String,
        parse: impl FnOnce(String) -> Result<R, ParseFailure>,
    ) -> Result<R, IntervalsApiException> {
        match parse(body) {
            Ok(value) => Ok(value),
            Err(failure) => {
                let detail = match &failure {
                    ParseFailure::Path(location) => format!(" at {location}"),
                    ParseFailure::NoPath(name) => format!(": {name}"),
                };
                Err(IntervalsApiException::new(
                    method.to_string(),
                    path.to_string(),
                    Some(status),
                    format!("{method} {path} returned an unreadable body{detail}"),
                    None,
                    false,
                ))
            }
        }
    }

    async fn send(
        &self,
        method: &'static str,
        path: &str,
        query: &[(String, String)],
        body: Option<&RequestBody>,
    ) -> Outcome {
        let url = match body {
            Some(RequestBody::Form(_)) => format!(
                "{}{}",
                self.base_url
                    .strip_suffix("/v1")
                    .unwrap_or(self.base_url.as_str()),
                path
            ),
            _ => format!("{}{}", self.base_url, path),
        };
        let mut headers = Vec::new();
        if !matches!(body, Some(RequestBody::Form(_))) {
            headers.push(("Authorization".to_string(), self.authorization.clone()));
        }
        if let Some(user_agent) = self.platform.outgoing_user_agent() {
            headers.push(("User-Agent".to_string(), user_agent));
        }
        headers.push(("Accept".to_string(), "application/json".to_string()));
        let body = body.map(|body| match body {
            RequestBody::Form(text) => TransportBody::Form(text.clone()),
            RequestBody::Json(text) => TransportBody::Json(text.clone()),
        });
        let request = TransportRequest {
            method,
            url,
            query: query.to_vec(),
            headers,
            body,
        };
        let outcome = match self.transport.send(&request).await {
            Ok(response) if (200..300).contains(&response.status) => Outcome::Success {
                status: response.status as i32,
                body: response.body,
            },
            Ok(response) => Outcome::Failure {
                status: Some(response.status as i32),
                cause: None,
            },
            Err(cause) => Outcome::Failure {
                status: None,
                cause: Some(cause),
            },
        };
        (self.logger)(format!("{method} {path} -> {}", outcome.summary()));
        outcome
    }
}

/// Percent-encodes an id as exactly one path segment, so no id can change which endpoint is
/// called. Kotlin's `require` throws `IllegalArgumentException`; the mirror returns an error with
/// no request, before anything is sent (module doc).
fn segment(id: &str) -> Result<String, IntervalsApiException> {
    if id.is_empty() || id.chars().all(|c| c == '.') {
        return Err(IntervalsApiException::without_cause(
            "",
            "",
            None,
            format!("Invalid intervals.icu id: \"{id}\""),
        ));
    }
    Ok(encode_url_path_part(id))
}

/// `body` as JSON, or the error Kotlin's `SerializationException` stands for (a non-finite number
/// the DTOs refuse to write), before anything is sent.
fn encode_body<B: Serialize>(
    method: &str,
    path: &str,
    body: &B,
) -> Result<String, IntervalsApiException> {
    serde_json::to_string(body).map_err(|error| {
        IntervalsApiException::new(
            method.to_string(),
            path.to_string(),
            None,
            format!("{method} {path} not sent: SerializationException: {error}"),
            Some(Box::new(error)),
            false,
        )
    })
}

/// Re-lists the folders and looks for the name the failed POST tried to create.
struct FolderCheck<'a> {
    owner_id: &'a str,
    name: &'a str,
}

impl DuplicateCheck<FolderDto> for FolderCheck<'_> {
    fn find<'a>(
        &'a self,
        client: &'a IntervalsClient,
        _failure: &'a Outcome,
    ) -> BoxFuture<'a, Result<Option<FolderDto>, IntervalsApiException>> {
        Box::pin(async move {
            let folders = client.get_folders(self.owner_id).await?;
            Ok(folders.into_iter().find(|folder| folder.name == self.name))
        })
    }
}

/// Re-lists the folder and looks for the day and name the failed POST tried to create.
struct WorkoutCheck<'a> {
    owner_id: &'a str,
    folder_id: i64,
    day: i32,
    name: &'a str,
}

impl DuplicateCheck<WorkoutDto> for WorkoutCheck<'_> {
    fn find<'a>(
        &'a self,
        client: &'a IntervalsClient,
        _failure: &'a Outcome,
    ) -> BoxFuture<'a, Result<Option<WorkoutDto>, IntervalsApiException>> {
        Box::pin(async move {
            let workouts = client.get_workouts(self.owner_id, self.folder_id).await?;
            Ok(workouts.into_iter().find(|workout| {
                workout.day == Some(self.day) && workout.name.as_deref() == Some(self.name)
            }))
        })
    }
}

/// Re-lists the athlete's events for the POST's first day and looks for one holding every field
/// the body sends, other than the events `existing` names.
struct AvailabilityCheck<'a> {
    athlete_id: &'a str,
    body: &'a AvailabilityEventDto,
    existing: &'a BTreeSet<i64>,
}

impl DuplicateCheck<EventDto> for AvailabilityCheck<'_> {
    fn find<'a>(
        &'a self,
        client: &'a IntervalsClient,
        _failure: &'a Outcome,
    ) -> BoxFuture<'a, Result<Option<EventDto>, IntervalsApiException>> {
        Box::pin(async move {
            let first = self
                .body
                .start_date_local
                .get(..DATE_LENGTH)
                .unwrap_or(self.body.start_date_local.as_str());
            let events = client
                .get_events(self.athlete_id, first, first, &BTreeSet::new())
                .await?;
            Ok(events.into_iter().find(|event| {
                !self.existing.contains(&event.id)
                    && event.category == self.body.category.name()
                    && event.start_date_local == self.body.start_date_local
                    && event.end_date_local.as_deref() == Some(self.body.end_date_local.as_str())
                    && event.name.as_deref() == Some(self.body.name.as_str())
                    && event.training_availability.as_deref()
                        == Some(self.body.training_availability.as_str())
                    && event.max_training_time
                        == self
                            .body
                            .max_training_time
                            .as_ref()
                            .and_then(|cap| cap.as_i64())
                            .and_then(|cap| i32::try_from(cap).ok())
                    && event.description.as_deref().unwrap_or("")
                        == self.body.description.as_deref().unwrap_or("")
            }))
        })
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_info;
    use crate::dtos::AvailabilityCategory;
    use crate::transport_platform::TransportResponse;
    use std::collections::BTreeMap;
    use std::future::Future;
    use std::task::{Context, Poll, Waker};

    // IntervalsClientTest:
    const TEST_API_KEY: &str = "synthetic-test-key-7f3a";
    const ATHLETE: &str = "i900001";
    // IntervalsClientWriteTest:
    const OWNER: &str = "i900001";
    const WRITE_ATHLETE: &str = "i900002";
    const FOLDER_ID: i64 = 700;
    const FOLDERS: &str = "/athlete/i900001/folders";
    const WORKOUTS: &str = "/athlete/i900001/workouts";

    /// The desktop platform the fake clients run on: the app user agent, uncertain-write replay
    /// allowed.
    struct DesktopPlatform;

    impl Platform for DesktopPlatform {
        fn outgoing_user_agent(&self) -> Option<String> {
            Some(app_info::USER_AGENT.to_string())
        }

        fn replay_uncertain_writes(&self) -> bool {
            true
        }
    }

    /// A request seen by [`FakeServer`]; `path` is relative to [`BASE_URL`], as Kotlin records it
    /// relative to `Url(BASE_URL).encodedPath`.
    #[derive(Clone)]
    struct RecordedRequest {
        method: String,
        path: String,
        query: Vec<(String, String)>,
        body: String,
        headers: Vec<(String, String)>,
    }

    type Handler =
        Arc<dyn Fn(&RecordedRequest) -> Result<TransportResponse, TransportFailure> + Send + Sync>;

    struct Route {
        method: String,
        path_regex: String,
        handlers: Arc<Mutex<Vec<Handler>>>,
    }

    /// A fake intervals.icu. Registering the same method and path pattern again queues another
    /// handler: successive calls consume the queue and its last handler answers every later call.
    /// Unmatched requests get 404 `{}`.
    #[derive(Clone)]
    struct FakeServer {
        routes: Arc<Mutex<Vec<Route>>>,
        recorded: Arc<Mutex<Vec<RecordedRequest>>>,
    }

    impl FakeServer {
        fn new() -> Self {
            Self {
                routes: Arc::new(Mutex::new(Vec::new())),
                recorded: Arc::new(Mutex::new(Vec::new())),
            }
        }

        fn on(&self, method: &str, path_regex: &str, handler: Handler) {
            let mut routes = self.routes.lock().unwrap();
            if let Some(route) = routes
                .iter()
                .find(|route| route.method == method && route.path_regex == path_regex)
            {
                route.handlers.lock().unwrap().push(handler);
            } else {
                routes.push(Route {
                    method: method.to_string(),
                    path_regex: path_regex.to_string(),
                    handlers: Arc::new(Mutex::new(vec![handler])),
                });
            }
        }

        fn on_json(&self, method: &str, path_regex: &str, status: u16, body: &str) {
            let body = body.to_string();
            self.on(
                method,
                path_regex,
                Arc::new(move |_request| {
                    Ok(TransportResponse {
                        status,
                        body: body.clone(),
                    })
                }),
            );
        }

        fn requests(&self) -> Vec<RecordedRequest> {
            self.recorded.lock().unwrap().clone()
        }

        /// Every request that is not a GET, i.e. every request that could change intervals.icu
        /// state.
        fn writes(&self) -> Vec<RecordedRequest> {
            self.requests()
                .into_iter()
                .filter(|request| request.method != "GET")
                .collect()
        }
    }

    impl Transport for FakeServer {
        fn send<'a>(
            &'a self,
            request: &'a TransportRequest<'a>,
        ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
            let routes = Arc::clone(&self.routes);
            let recorded = Arc::clone(&self.recorded);
            Box::pin(async move {
                // Kotlin records the path relative to `Url(BASE_URL).encodedPath`, which for the
                // OAuth exchange (base without "/v1") leaves the "/api/…" prefix in place.
                let after_host = request
                    .url
                    .strip_prefix("https://intervals.icu")
                    .unwrap_or(request.url.as_str());
                let path = after_host
                    .strip_prefix("/api/v1")
                    .unwrap_or(after_host)
                    .to_string();
                let body = match &request.body {
                    Some(TransportBody::Form(text)) | Some(TransportBody::Json(text)) => {
                        text.clone()
                    }
                    None => String::new(),
                };
                let entry = RecordedRequest {
                    method: request.method.to_string(),
                    path: path.clone(),
                    query: request.query.clone(),
                    body,
                    headers: request.headers.clone(),
                };
                recorded.lock().unwrap().push(entry.clone());
                let handler = {
                    let routes = routes.lock().unwrap();
                    routes
                        .iter()
                        .find(|route| {
                            route.method == entry.method
                                && path_matches(&route.path_regex, &entry.path)
                        })
                        .map(|route| {
                            let mut handlers = route.handlers.lock().unwrap();
                            if handlers.len() > 1 {
                                handlers.remove(0)
                            } else {
                                handlers[0].clone()
                            }
                        })
                };
                match handler {
                    Some(handler) => handler(&entry),
                    None => Ok(TransportResponse {
                        status: 404,
                        body: "{}".to_string(),
                    }),
                }
            })
        }
    }

    enum Token<'a> {
        Literal(&'a str),
        NoSlash,
        Any,
    }

    /// Splits a registered pattern into the subset the mirrored tests use: literals, `[^/]+` and
    /// `.+`. Kotlin uses a full `Regex`; the data crate adds no regex dependency (module doc,
    /// DECISIONS batch 37).
    fn tokenize(pattern: &str) -> Vec<Token<'_>> {
        let mut tokens = Vec::new();
        let mut rest = pattern;
        loop {
            let no_slash = rest.find("[^/]+");
            let any = rest.find(".+");
            let (index, token, length) = match (no_slash, any) {
                (Some(a), Some(b)) if a <= b => (a, Token::NoSlash, "[^/]+".len()),
                (Some(_), Some(b)) => (b, Token::Any, ".+".len()),
                (Some(a), None) => (a, Token::NoSlash, "[^/]+".len()),
                (None, Some(b)) => (b, Token::Any, ".+".len()),
                (None, None) => {
                    if !rest.is_empty() {
                        tokens.push(Token::Literal(rest));
                    }
                    break;
                }
            };
            if index > 0 {
                tokens.push(Token::Literal(&rest[..index]));
            }
            tokens.push(token);
            rest = &rest[index + length..];
        }
        tokens
    }

    fn path_matches(pattern: &str, path: &str) -> bool {
        matches_tokens(path, &tokenize(pattern))
    }

    fn matches_tokens(path: &str, tokens: &[Token<'_>]) -> bool {
        match tokens.first() {
            None => path.is_empty(),
            Some(Token::Literal(literal)) => {
                path.starts_with(literal) && matches_tokens(&path[literal.len()..], &tokens[1..])
            }
            Some(Token::NoSlash) => (1..=path.len()).any(|length| {
                !path[..length].contains('/') && matches_tokens(&path[length..], &tokens[1..])
            }),
            Some(Token::Any) => {
                (1..=path.len()).any(|length| matches_tokens(&path[length..], &tokens[1..]))
            }
        }
    }

    /// Drives `future` to completion on the current thread. Every fake-transport future is
    /// immediately ready, so one poll completes; the spin cap guards a bug.
    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let waker = Waker::noop();
        let mut cx = Context::from_waker(waker);
        let mut spins = 0;
        loop {
            match future.as_mut().poll(&mut cx) {
                Poll::Ready(value) => return value,
                Poll::Pending => {
                    spins += 1;
                    assert!(spins < 100_000, "the future never completed");
                    std::hint::spin_loop();
                }
            }
        }
    }

    /// Builds a client on `server`'s engine; retry waits are appended to `delays` instead of
    /// being slept.
    fn test_client(
        server: &FakeServer,
        api_key: &str,
        logger: Logger,
        delays: Arc<Mutex<Vec<u64>>>,
    ) -> IntervalsClient {
        let delay_delays = Arc::clone(&delays);
        IntervalsClient::new(
            Box::new(server.clone()),
            ApiCredentials::new(api_key.to_string(), false),
            BASE_URL.to_string(),
            Box::new(move |millis| {
                delay_delays.lock().unwrap().push(millis);
                Box::pin(std::future::ready(()))
            }),
            logger,
            Box::new(DesktopPlatform),
        )
    }

    /// A client whose retry waits record its [`ConnectionStatus`] while they wait.
    fn status_client(
        server: &FakeServer,
        waiting: Arc<Mutex<Vec<ConnectionStatus>>>,
    ) -> IntervalsClient {
        let status = Arc::new(Mutex::new(ConnectionStatus::Unknown));
        let delay_status = Arc::clone(&status);
        let delay_waiting = Arc::clone(&waiting);
        IntervalsClient::with_status(
            Box::new(server.clone()),
            ApiCredentials::new(TEST_API_KEY.to_string(), false),
            BASE_URL.to_string(),
            Box::new(move |_millis| {
                delay_waiting
                    .lock()
                    .unwrap()
                    .push(*delay_status.lock().unwrap());
                Box::pin(std::future::ready(()))
            }),
            Box::new(|_| {}),
            Box::new(DesktopPlatform),
            status,
        )
    }

    fn single<T>(mut items: Vec<T>) -> T {
        assert_eq!(1, items.len(), "expected exactly one item");
        items.pop().unwrap()
    }

    fn header<'a>(request: &'a RecordedRequest, name: &str) -> Option<&'a str> {
        request
            .headers
            .iter()
            .find(|(header, _)| header == name)
            .map(|(_, value)| value.as_str())
    }

    fn query_value<'a>(request: &'a RecordedRequest, name: &str) -> Option<&'a str> {
        request
            .query
            .iter()
            .find(|(key, _)| key == name)
            .map(|(_, value)| value.as_str())
    }

    fn query_map(request: &RecordedRequest) -> BTreeMap<String, String> {
        request.query.iter().cloned().collect()
    }

    fn decode_url_part(text: &str) -> String {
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

    fn folder_dto(id: i64, name: &str) -> FolderDto {
        FolderDto {
            id,
            name: name.to_string(),
            r#type: None,
            start_date_local: None,
            athlete_id: None,
            description: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    fn athlete_json() -> String {
        format!(
            r#"{{"id":"{ATHLETE}","name":"Test Runner","icu_api_key":"{TEST_API_KEY}","sportSettings":[]}}"#
        )
    }

    fn activities(id_and_start: &[(&str, &str)]) -> String {
        let items: Vec<String> = id_and_start
            .iter()
            .map(|(id, start)| {
                format!(r#"{{"id":"{id}","start_date_local":"{start}","type":"Run"}}"#)
            })
            .collect();
        format!("[{}]", items.join(","))
    }

    fn ids_in_path(path: &str) -> Vec<String> {
        path.rsplit('/')
            .next()
            .unwrap_or("")
            .split(',')
            .map(String::from)
            .collect()
    }

    fn folder_body() -> FolderCreateDto {
        FolderCreateDto {
            r#type: "PLAN".to_string(),
            name: "Test Plan".to_string(),
            start_date_local: "2026-01-05T00:00:00".to_string(),
            activity_types: vec!["Run".to_string()],
            workout_targets: vec!["PACE".to_string()],
            description: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    fn workout_body() -> WorkoutCreateDto {
        WorkoutCreateDto {
            folder_id: FOLDER_ID,
            r#type: "Run".to_string(),
            day: 2,
            name: "Tempo".to_string(),
            description: "- 5km Z2 Pace".to_string(),
        }
    }

    #[test]
    fn missing_or_blank_plan_zone_uses_the_profile_zone_while_a_present_plan_zone_takes_precedence()
    {
        // IntervalsClientTest.`missing or blank plan zone uses the profile zone while a present plan zone takes precedence`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let plan_path = "/athlete/i900001/training-plan";
        server.on_json("GET", plan_path, 200, r#"{"timezone":null}"#);
        server.on_json("GET", plan_path, 200, r#"{"timezone":"  "}"#);
        server.on_json("GET", plan_path, 200, r#"{"timezone":"Europe/London"}"#);
        server.on_json("GET", plan_path, 200, r#"{"timezone":"invalid-zone"}"#);
        server.on_json(
            "GET",
            "/athlete/i900001",
            200,
            r#"{"id":"i900001","timezone":"America/Chicago"}"#,
        );

        assert_eq!(
            Some("America/Chicago"),
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
        assert_eq!(
            Some("America/Chicago"),
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
        assert_eq!(
            Some("Europe/London"),
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
        assert_eq!(
            Some("invalid-zone"),
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
        assert_eq!(
            2,
            server
                .requests()
                .iter()
                .filter(|request| request.path == "/athlete/i900001")
                .count()
        );
    }

    #[test]
    fn missing_or_failed_profile_leaves_the_plan_zone_unknown() {
        // IntervalsClientTest.`missing or failed profile leaves the plan zone unknown`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001/training-plan",
            200,
            r#"{"timezone":null}"#,
        );
        server.on_json(
            "GET",
            "/athlete/i900001",
            200,
            r#"{"id":"i900001","timezone":null}"#,
        );
        server.on_json("GET", "/athlete/i900001", 403, "{}");

        assert_eq!(
            None,
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
        assert_eq!(
            None,
            block_on(client.get_training_plan(ATHLETE))
                .unwrap()
                .timezone
                .as_deref()
        );
    }

    #[test]
    fn folder_document_retains_fields_not_represented_by_the_folder_dto() {
        // IntervalsClientTest.`folder document retains fields not represented by the folder DTO`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001/folders",
            200,
            r#"[{"id":42,"name":"Plan","owner":{"name":"Runner"},"visibility":"PRIVATE","future_field":[1,null]}]"#,
        );
        let folder = single(block_on(client.get_folder_documents(ATHLETE)).unwrap());
        assert_eq!(Some("PRIVATE"), folder["visibility"].as_str());
        assert_eq!(Some("Runner"), folder["owner"]["name"].as_str());
        assert_eq!("[1,null]", folder["future_field"].to_string());
        assert!(single(server.requests()).query.is_empty());
        assert!(server.writes().is_empty());
    }

    #[test]
    fn folder_update_sends_the_complete_document_to_the_owner_without_a_query() {
        // IntervalsClientTest.`folder update sends the complete document to the owner without a query`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let body = r#"{"id":42,"name":"Plan","owner":{"name":"Runner"},"visibility":"PRIVATE","description":"New"}"#;
        server.on_json("PUT", "/athlete/i900001/folders/42", 200, body);
        let document: Value = serde_json::from_str(body).unwrap();

        assert_eq!(
            document,
            block_on(client.update_folder_document(ATHLETE, 42, &document)).unwrap()
        );
        let request = single(server.requests());
        assert_eq!(
            ("PUT", "/athlete/i900001/folders/42"),
            (request.method.as_str(), request.path.as_str())
        );
        assert!(request.query.is_empty());
        assert_eq!(
            document,
            serde_json::from_str::<Value>(&request.body).unwrap()
        );
    }

    #[test]
    fn a_failed_full_folder_update_is_not_replayed() {
        // IntervalsClientTest.`a failed full folder update is not replayed`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        let path = "/athlete/i900001/folders/42";
        server.on_json("PUT", path, 502, "{}");
        server.on_json("PUT", path, 200, r#"{"id":42}"#);

        let document: Value = serde_json::from_str(r#"{"id":42}"#).unwrap();
        let error = block_on(client.update_folder_document(ATHLETE, 42, &document)).unwrap_err();

        assert!(error.write_outcome_uncertain);
        assert_eq!(1, server.writes().len());
        assert!(delays.lock().unwrap().is_empty());
    }

    #[test]
    fn a_full_folder_update_with_a_lost_response_is_not_replayed() {
        // IntervalsClientTest.`a full folder update with a lost response is not replayed`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        let path = "/athlete/i900001/folders/42";
        server.on(
            "PUT",
            path,
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json("PUT", path, 200, r#"{"id":42}"#);

        let document: Value = serde_json::from_str(r#"{"id":42}"#).unwrap();
        let error = block_on(client.update_folder_document(ATHLETE, 42, &document)).unwrap_err();

        assert!(error.write_outcome_uncertain);
        assert_eq!(1, server.writes().len());
        assert!(delays.lock().unwrap().is_empty());
    }

    #[test]
    fn every_request_carries_basic_auth_and_the_app_user_agent() {
        // IntervalsClientTest.`every request carries basic auth and the app user agent`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("GET", "/athlete/i900001", 200, &athlete_json());
        server.on_json("GET", "/athlete/i900001/folders", 200, "[]");
        server.on_json("PUT", "/athlete/i900001/training-plan", 200, "{}");

        block_on(client.get_athlete(ATHLETE)).unwrap();
        block_on(client.get_folders(ATHLETE)).unwrap();
        block_on(client.apply_training_plan(ATHLETE, 7, "2026-01-05")).unwrap();

        let expected_auth =
            ApiCredentials::new(TEST_API_KEY.to_string(), false).authorization_header();
        assert_eq!(3, server.requests().len());
        for request in &server.requests() {
            assert_eq!(
                Some(expected_auth.as_str()),
                header(request, "Authorization"),
                "{} {}",
                request.method,
                request.path
            );
            assert_eq!(
                Some(app_info::USER_AGENT),
                header(request, "User-Agent"),
                "{} {}",
                request.method,
                request.path
            );
        }
        assert_eq!(
            app_info::USER_AGENT,
            format!("RunningCoach/{}", app_info::VERSION)
        );
        let parts: Vec<&str> = app_info::VERSION.split('.').collect();
        assert_eq!(3, parts.len());
        assert!(parts
            .iter()
            .all(|part| !part.is_empty() && part.chars().all(|c| c.is_ascii_digit())));
    }

    #[test]
    fn a_retryable_status_is_retried_until_the_first_success_is_returned() {
        // IntervalsClientTest.`a retryable status is retried until the first success is returned`
        // (parameterized over 429, 500, 502, 503, 504)
        for status in [429, 500, 502, 503, 504] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            server.on_json("GET", "/athlete/i900001/folders", status as u16, "{}");
            server.on_json("GET", "/athlete/i900001/folders", status as u16, "{}");
            server.on_json(
                "GET",
                "/athlete/i900001/folders",
                200,
                r#"[{"id":11,"name":"Plan A"}]"#,
            );

            let folders = block_on(client.get_folders(ATHLETE)).unwrap();

            assert_eq!(vec![folder_dto(11, "Plan A")], folders);
            assert_eq!(3, server.requests().len());
        }
    }

    #[test]
    fn a_transport_exception_is_retried_until_the_first_success_is_returned() {
        // IntervalsClientTest.`a transport exception is retried until the first success is returned`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "GET",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json(
            "GET",
            "/athlete/i900001/folders",
            200,
            r#"[{"id":11,"name":"Plan A"}]"#,
        );

        assert_eq!(
            vec![folder_dto(11, "Plan A")],
            block_on(client.get_folders(ATHLETE)).unwrap()
        );
        assert_eq!(2, server.requests().len());
    }

    #[test]
    fn a_put_is_retried_on_a_retryable_status() {
        // IntervalsClientTest.`a PUT is retried on a retryable status`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("PUT", "/athlete/i900001/workouts/42", 502, "{}");
        server.on_json(
            "PUT",
            "/athlete/i900001/workouts/42",
            200,
            r#"{"id":42,"name":"Easy"}"#,
        );

        let workout = block_on(client.update_workout(
            ATHLETE,
            42,
            &WorkoutUpdateDto {
                name: "Easy".to_string(),
                description: Some("- 5km Z2 Pace".to_string()),
                day: None,
            },
        ))
        .unwrap();

        assert_eq!(42, workout.id);
        assert_eq!(2, server.writes().len());
    }

    #[test]
    fn a_delete_is_retried_on_a_retryable_status() {
        // IntervalsClientTest.`a DELETE is retried on a retryable status`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        server.on_json("DELETE", "/athlete/i900001/events/42", 503, "{}");
        server.on_json("DELETE", "/athlete/i900001/events/42", 200, "{}");

        block_on(client.delete_event(ATHLETE, 42)).unwrap();

        assert_eq!(
            vec!["DELETE", "DELETE"],
            server
                .requests()
                .iter()
                .map(|request| request.method.as_str())
                .collect::<Vec<_>>()
        );
        assert_eq!(vec![2000], *delays.lock().unwrap());
    }

    #[test]
    fn delete_event_sends_one_delete_of_that_event_alone_with_no_query_and_no_body() {
        // IntervalsClientTest.`deleteEvent sends one DELETE of that event alone, with no query and no body`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("DELETE", "/athlete/i900001/events/42", 200, "{}");

        block_on(client.delete_event(ATHLETE, 42)).unwrap();

        let request = single(server.requests());
        assert_eq!(
            ("DELETE", "/athlete/i900001/events/42"),
            (request.method.as_str(), request.path.as_str())
        );
        assert!(request.query.is_empty());
        assert_eq!("", request.body);
    }

    #[test]
    fn five_failures_raise_an_error_naming_method_path_and_last_status_and_send_no_sixth_request() {
        // IntervalsClientTest.`five failures raise an error naming method, path and last status and send no sixth request`
        // (parameterized over GET, PUT, DELETE)
        for method in ["GET", "PUT", "DELETE"] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            let path = match method {
                "GET" => "/athlete/i900001/folders",
                "PUT" => "/athlete/i900001/workouts/42",
                _ => "/athlete/i900001/events/42",
            };
            server.on_json(method, path, 503, "{}");

            let error = match method {
                "GET" => block_on(client.get_folders(ATHLETE)).unwrap_err(),
                "PUT" => block_on(client.update_workout(
                    ATHLETE,
                    42,
                    &WorkoutUpdateDto {
                        name: "Easy".to_string(),
                        description: Some("- 5km Z2 Pace".to_string()),
                        day: None,
                    },
                ))
                .unwrap_err(),
                _ => block_on(client.delete_event(ATHLETE, 42)).unwrap_err(),
            };

            assert_eq!(MAX_ATTEMPTS, server.requests().len());
            assert_eq!(method, error.method);
            assert_eq!(path, error.path);
            assert_eq!(Some(503), error.status);
            assert!(error.message.contains(method), "{}", error.message);
            assert!(error.message.contains(path), "{}", error.message);
            assert!(error.message.contains("503"), "{}", error.message);
        }
    }

    #[test]
    fn five_transport_failures_raise_an_error_naming_the_exception() {
        // IntervalsClientTest.`five transport failures raise an error naming the exception`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "GET",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );

        let error = block_on(client.get_folders(ATHLETE)).unwrap_err();

        assert_eq!(MAX_ATTEMPTS, server.requests().len());
        assert_eq!(None, error.status);
        assert!(
            error.message.contains("GET /athlete/i900001/folders"),
            "{}",
            error.message
        );
        assert!(
            error.message.contains("IOException: connection reset"),
            "{}",
            error.message
        );
    }

    #[test]
    fn a_non_retryable_status_is_sent_exactly_once() {
        // IntervalsClientTest.`a non-retryable status is sent exactly once`
        // (parameterized over 400, 401, 403, 404)
        for status in [400, 401, 403, 404] {
            let server = FakeServer::new();
            let delays = Arc::new(Mutex::new(Vec::new()));
            let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
            server.on_json("GET", "/athlete/i900001", status as u16, "{}");

            let error = block_on(client.get_athlete(ATHLETE)).unwrap_err();

            assert_eq!(1, server.requests().len());
            assert_eq!(Some(status), error.status);
            assert!(delays.lock().unwrap().is_empty());
        }
    }

    #[test]
    fn retry_waits_are_2_4_6_and_8_seconds_through_the_injected_delay() {
        // IntervalsClientTest.`retry waits are 2, 4, 6 and 8 seconds through the injected delay`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        server.on_json("GET", "/athlete/i900001/folders", 429, "{}");

        block_on(client.get_folders(ATHLETE)).unwrap_err();

        assert_eq!(vec![2000, 4000, 6000, 8000], *delays.lock().unwrap());
    }

    #[test]
    fn sec_0f_ac_125_any_response_an_error_status_included_leaves_the_status_connected_and_a_503_retry_waits_reconnecting(
    ) {
        // IntervalsClientTest.`§0f AC 125 any response, an error status included, leaves the status
        // CONNECTED and a 503 retry waits RECONNECTING`
        let server = FakeServer::new();
        let waiting = Arc::new(Mutex::new(Vec::new()));
        let watched = status_client(&server, Arc::clone(&waiting));
        server.on_json("GET", "/athlete/i900001", 200, &athlete_json());
        server.on_json("GET", "/athlete/i900001/folders", 503, "{}");
        server.on_json("GET", "/athlete/i900001/folders", 200, "[]");
        server.on_json("GET", "/athlete/i900001/events", 404, "{}");
        assert_eq!(ConnectionStatus::Unknown, watched.status());

        block_on(watched.get_athlete(ATHLETE)).unwrap();
        assert_eq!(ConnectionStatus::Connected, watched.status());
        block_on(watched.get_folders(ATHLETE)).unwrap();
        assert_eq!(
            vec![ConnectionStatus::Reconnecting],
            *waiting.lock().unwrap()
        );
        assert_eq!(ConnectionStatus::Connected, watched.status());
        block_on(watched.get_events(ATHLETE, "2026-01-05", "2026-01-11", &BTreeSet::new()))
            .unwrap_err();
        assert_eq!(ConnectionStatus::Connected, watched.status());
    }

    #[test]
    fn sec_0f_ac_125_network_failures_wait_reconnecting_end_offline_once_no_retry_is_left_and_the_next_response_reconnects(
    ) {
        // IntervalsClientTest.`§0f AC 125 network failures wait RECONNECTING, end OFFLINE once no
        // retry is left, and the next response reconnects`
        let server = FakeServer::new();
        let waiting = Arc::new(Mutex::new(Vec::new()));
        let watched = status_client(&server, Arc::clone(&waiting));
        server.on(
            "GET",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json("GET", "/athlete/i900001", 200, &athlete_json());

        block_on(watched.get_folders(ATHLETE)).unwrap_err();
        assert_eq!(
            vec![ConnectionStatus::Reconnecting; MAX_ATTEMPTS - 1],
            *waiting.lock().unwrap()
        );
        assert_eq!(ConnectionStatus::Offline, watched.status());

        block_on(watched.get_athlete(ATHLETE)).unwrap();
        assert_eq!(ConnectionStatus::Connected, watched.status());
    }

    /// The five engine failures the Kotlin `transportFailures` source names; CIO's unresolved host
    /// is no `IOException`, the rest are. The mirror keeps the names as the failure `kind`.
    fn transport_failures() -> Vec<(&'static str, TransportFailure)> {
        vec![
            (
                "UnresolvedAddressException",
                failure("UnresolvedAddressException", ""),
            ),
            (
                "ConnectException",
                failure("ConnectException", "Connection refused"),
            ),
            (
                "UnknownHostException",
                failure("UnknownHostException", "intervals.icu"),
            ),
            (
                "SocketTimeoutException",
                failure("SocketTimeoutException", "Read timed out"),
            ),
            (
                "HttpRequestTimeoutException",
                failure(
                    "HttpRequestTimeoutException",
                    &format!("{BASE_URL}/athlete"),
                ),
            ),
        ]
    }

    fn failure(kind: &str, message: &str) -> TransportFailure {
        TransportFailure {
            kind: kind.to_string(),
            message: message.to_string(),
        }
    }

    #[test]
    fn sec_0f_ac_125_every_engine_transport_failure_is_retried_waits_reconnecting_and_ends_offline()
    {
        // IntervalsClientTest.`§0f AC 125 every engine transport failure is retried, waits
        // RECONNECTING and ends OFFLINE` (parameterized over the five named failures)
        for (name, transport_failure) in transport_failures() {
            let server = FakeServer::new();
            let waiting = Arc::new(Mutex::new(Vec::new()));
            let watched = status_client(&server, Arc::clone(&waiting));
            server.on(
                "GET",
                "/athlete/i900001/folders",
                Arc::new(move |_| {
                    Err(failure(
                        transport_failure.kind.as_str(),
                        &transport_failure.message,
                    ))
                }),
            );

            let error = block_on(watched.get_folders(ATHLETE)).unwrap_err();

            assert_eq!(MAX_ATTEMPTS, server.requests().len(), "{name}");
            assert_eq!(None, error.status, "{name}");
            assert_eq!(
                vec![ConnectionStatus::Reconnecting; MAX_ATTEMPTS - 1],
                *waiting.lock().unwrap(),
                "{name}"
            );
            assert_eq!(ConnectionStatus::Offline, watched.status(), "{name}");
        }
    }

    #[test]
    fn an_engine_transport_failure_followed_by_a_response_returns_that_response() {
        // IntervalsClientTest.`an engine transport failure followed by a response returns that
        // response` (parameterized over the five named failures)
        for (name, transport_failure) in transport_failures() {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            server.on(
                "GET",
                "/athlete/i900001/folders",
                Arc::new(move |_| {
                    Err(failure(
                        transport_failure.kind.as_str(),
                        &transport_failure.message,
                    ))
                }),
            );
            server.on_json(
                "GET",
                "/athlete/i900001/folders",
                200,
                r#"[{"id":11,"name":"Plan A"}]"#,
            );

            assert_eq!(
                vec![folder_dto(11, "Plan A")],
                block_on(client.get_folders(ATHLETE)).unwrap(),
                "{name}"
            );
            assert_eq!(2, server.requests().len(), "{name}");
        }
    }

    #[test]
    fn sec_0f_ac_125_a_first_response_with_an_error_status_turns_a_fresh_client_connected() {
        // IntervalsClientTest.`§0f AC 125 a first response with an error status turns a fresh
        // client CONNECTED`
        let server = FakeServer::new();
        let watched = status_client(&server, Arc::new(Mutex::new(Vec::new())));
        server.on_json("GET", "/athlete/i900001", 404, "{}");
        assert_eq!(ConnectionStatus::Unknown, watched.status());

        block_on(watched.get_athlete(ATHLETE)).unwrap_err();

        assert_eq!(ConnectionStatus::Connected, watched.status());
    }

    #[test]
    fn sec_0f_ac_125_an_error_status_response_after_going_offline_reconnects() {
        // IntervalsClientTest.`§0f AC 125 an error-status response after going OFFLINE reconnects`
        let server = FakeServer::new();
        let watched = status_client(&server, Arc::new(Mutex::new(Vec::new())));
        server.on(
            "GET",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json("GET", "/athlete/i900001", 404, "{}");
        block_on(watched.get_folders(ATHLETE)).unwrap_err();
        assert_eq!(ConnectionStatus::Offline, watched.status());

        block_on(watched.get_athlete(ATHLETE)).unwrap_err();

        assert_eq!(ConnectionStatus::Connected, watched.status());
    }

    #[test]
    fn sec_0f_ac_125_a_server_answering_503_to_every_attempt_waits_reconnecting_and_ends_connected_not_offline(
    ) {
        // IntervalsClientTest.`§0f AC 125 a server answering 503 to every attempt waits
        // RECONNECTING and ends CONNECTED, not OFFLINE`
        let server = FakeServer::new();
        let waiting = Arc::new(Mutex::new(Vec::new()));
        let watched = status_client(&server, Arc::clone(&waiting));
        server.on_json("GET", "/athlete/i900001/folders", 503, "{}");

        let error = block_on(watched.get_folders(ATHLETE)).unwrap_err();

        assert_eq!(Some(503), error.status);
        assert_eq!(
            vec![ConnectionStatus::Reconnecting; MAX_ATTEMPTS - 1],
            *waiting.lock().unwrap()
        );
        assert_eq!(ConnectionStatus::Connected, watched.status());
    }

    #[test]
    fn sec_0f_ac_125_a_post_failing_on_the_network_every_attempt_ends_offline_after_its_duplicate_checks(
    ) {
        // IntervalsClientTest.`§0f AC 125 a POST failing on the network every attempt ends OFFLINE
        // after its duplicate checks`
        let server = FakeServer::new();
        let watched = status_client(&server, Arc::new(Mutex::new(Vec::new())));
        server.on(
            "POST",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json("GET", "/athlete/i900001/folders", 200, "[]");

        block_on(watched.create_folder(ATHLETE, &folder_body())).unwrap_err();

        assert_eq!(
            MAX_ATTEMPTS,
            server
                .requests()
                .iter()
                .filter(|request| request.method == "POST")
                .count()
        );
        assert_eq!(ConnectionStatus::Offline, watched.status());
    }

    #[test]
    fn the_api_key_never_appears_in_credentials_exception_messages_or_log_lines() {
        // IntervalsClientTest.`the api key never appears in credentials, exception messages or log lines`
        let server = FakeServer::new();
        let log_lines = Arc::new(Mutex::new(Vec::new()));
        let logger_lines = Arc::clone(&log_lines);
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(move |line| logger_lines.lock().unwrap().push(line)),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("GET", "/athlete/i900001", 401, "{}");
        server.on(
            "GET",
            "/athlete/i900001/folders",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json("PUT", "/athlete/i900001/workouts/42", 500, "{}");

        let errors = vec![
            block_on(client.get_athlete(ATHLETE)).unwrap_err(),
            block_on(client.get_folders(ATHLETE)).unwrap_err(),
            block_on(client.update_workout(
                ATHLETE,
                42,
                &WorkoutUpdateDto {
                    name: "Easy".to_string(),
                    description: Some("x".to_string()),
                    day: None,
                },
            ))
            .unwrap_err(),
        ];

        assert!(!ApiCredentials::new(TEST_API_KEY.to_string(), false)
            .to_string()
            .contains(TEST_API_KEY));
        for error in &errors {
            assert!(!error.to_string().contains(TEST_API_KEY), "{error}");
        }
        // One line per attempt: 1 (401) + 5 (transport) + 5 (500).
        assert_eq!(
            11,
            log_lines.lock().unwrap().len(),
            "{:?}",
            log_lines.lock().unwrap()
        );
        for line in log_lines.lock().unwrap().iter() {
            assert!(!line.contains(TEST_API_KEY), "{line}");
        }
    }

    #[test]
    fn an_athlete_payload_with_icu_api_key_yields_a_model_without_the_key() {
        // IntervalsClientTest.`an athlete payload with icu_api_key yields a model without the key`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("GET", "/athlete/i900001", 200, &athlete_json());

        let athlete = block_on(client.get_athlete(ATHLETE)).unwrap();

        assert_eq!(ATHLETE, athlete.id);
        assert_eq!(Some("Test Runner"), athlete.name.as_deref());
        assert!(!format!("{athlete:?}").contains(TEST_API_KEY));
        let reencoded = serde_json::to_string(&athlete).unwrap();
        assert!(!reencoded.contains("icu_api_key"), "{reencoded}");
        assert!(!reencoded.contains(TEST_API_KEY), "{reencoded}");
    }

    #[test]
    fn an_unreadable_athlete_payload_with_icu_api_key_fails_without_the_key_in_the_error() {
        // IntervalsClientTest.`an unreadable athlete payload with icu_api_key fails without the key
        // in the error` (parameterized over three payloads)
        for payload in [
            format!(r#"{{"id":123,"name":"Test Runner","icu_api_key":"{TEST_API_KEY}"}}"#),
            format!(
                r#"{{"id":"{ATHLETE}","sportSettings":"none","icu_api_key":"{TEST_API_KEY}"}}"#
            ),
            format!(r#"{{"id":"{ATHLETE}","icu_api_key":"{TEST_API_KEY}","name":""#),
        ] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            server.on_json("GET", "/athlete/i900001", 200, &payload);

            let error = block_on(client.get_athlete(ATHLETE)).unwrap_err();

            assert_eq!("GET", error.method);
            assert_eq!("/athlete/i900001", error.path);
            assert_eq!(200, error.status.unwrap());
            assert_eq!(1, server.requests().len());
            // The mirror never chains a parse cause (the message names only the JSON location),
            // so the whole chain is the error itself; neither it nor its Debug holds the key.
            assert!(!error.to_string().contains(TEST_API_KEY), "{error}");
            assert!(!format!("{error:?}").contains(TEST_API_KEY));
        }
    }

    #[test]
    fn an_unreadable_response_body_fails_with_the_method_and_path_but_without_the_body() {
        // IntervalsClientTest.`an unreadable response body fails with the method and path but
        // without the body`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let body = r#"{"unexpected":"synthetic-body-text"}"#;
        server.on_json("GET", "/athlete/i900001/folders", 200, body);
        server.on_json("PUT", "/athlete/i900001/workouts/42", 200, body);
        server.on_json(
            "GET",
            "/athlete/i900001/wellness",
            200,
            r#"[{"restingHR":48}]"#,
        );

        let errors = vec![
            block_on(client.get_folders(ATHLETE)).unwrap_err(),
            block_on(client.update_workout(
                ATHLETE,
                42,
                &WorkoutUpdateDto {
                    name: "Easy".to_string(),
                    description: Some("x".to_string()),
                    day: None,
                },
            ))
            .unwrap_err(),
            block_on(client.get_wellness(ATHLETE, "2026-03-01", "2026-03-02")).unwrap_err(),
        ];

        assert_eq!(
            vec!["GET", "PUT", "GET"],
            errors
                .iter()
                .map(|error| error.method.as_str())
                .collect::<Vec<_>>()
        );
        assert_eq!(3, server.requests().len());
        for error in &errors {
            assert!(
                error.message.contains(&format!(
                    "{} {} returned an unreadable body",
                    error.method, error.path
                )),
                "{}",
                error.message
            );
            assert!(
                !error.to_string().contains("synthetic-body-text"),
                "{error}"
            );
            assert!(error.cause.is_none());
        }
    }

    #[test]
    fn a_missing_or_mistyped_field_is_named_with_the_method_and_endpoint_path() {
        // IntervalsClientTest.`a missing or mistyped field is named with the method and endpoint
        // path` (parameterized over two bodies)
        for body in [
            r#"[{"name":"Plan A"}]"#,
            r#"[{"id":"eleven","name":"Plan A"}]"#,
        ] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            server.on_json("GET", "/athlete/i900001/folders", 200, body);

            let error = block_on(client.get_folders(ATHLETE)).unwrap_err();

            assert_eq!(
                "GET /athlete/i900001/folders returned an unreadable body at $[0].id",
                error.message
            );
        }
    }

    #[test]
    fn a_mistyped_value_that_itself_reads_like_a_path_is_not_reflected_into_the_message() {
        // IntervalsClientTest.`a mistyped value that itself reads like a path is not reflected into
        // the message`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        // kotlinx quotes a mistyped number before its own trailing "at path:" suffix.
        server.on_json(
            "GET",
            "/athlete/i900001/activities",
            200,
            r#"[{"id":"a1","start_date_local":"2026-03-01","distance":"at path: $SECRET-BODY-VALUE-123"}]"#,
        );

        let error = block_on(client.get_activities(
            ATHLETE,
            "2026-01-01",
            "2026-03-31",
            ACTIVITY_PAGE_LIMIT,
        ))
        .unwrap_err();

        assert_eq!(
            "GET /athlete/i900001/activities returned an unreadable body at $[0].distance",
            error.message
        );
    }

    #[test]
    fn a_profile_missing_its_id_names_the_field_at_the_root_of_the_athlete_endpoint() {
        // IntervalsClientTest.`a profile missing its id names the field at the root of the athlete
        // endpoint`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001",
            200,
            &format!(r#"{{"name":"SECRET-BODY-VALUE-123","icu_api_key":"{TEST_API_KEY}"}}"#),
        );

        let error = block_on(client.get_athlete(ATHLETE)).unwrap_err();

        assert_eq!(
            "GET /athlete/i900001 returned an unreadable body at $.id",
            error.message
        );
    }

    #[test]
    fn a_body_that_is_not_the_expected_json_shape_names_the_failure_type_when_no_path_is_reported()
    {
        // IntervalsClientTest.`a body that is not the expected JSON shape names the failure type
        // when no path is reported`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001",
            200,
            r#"[{"id":"i900001","name":"SECRET-BODY-VALUE-123"}]"#,
        );

        let error = block_on(client.get_athlete(ATHLETE)).unwrap_err();

        assert_eq!(
            "GET /athlete/i900001 returned an unreadable body: IllegalArgumentException",
            error.message
        );
    }

    #[test]
    fn an_unreadable_body_message_holds_neither_the_body_nor_the_key_nor_any_json_value() {
        // IntervalsClientTest.`an unreadable body message holds neither the body nor the key nor
        // any JSON value`
        let server = FakeServer::new();
        let body_sentinel = "SECRET-BODY-VALUE-123";
        let key_sentinel = "TEST-KEY-XYZ";
        server.on_json(
            "GET",
            "/athlete/i900001/folders",
            200,
            &format!(r#"[{{"id":"{body_sentinel}","name":"{key_sentinel}"}}]"#),
        );

        let client = test_client(
            &server,
            key_sentinel,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let error = block_on(client.get_folders(ATHLETE)).unwrap_err();

        let message = error.message.as_str();
        assert!(
            message.starts_with("GET /athlete/i900001/folders returned an unreadable body"),
            "{message}"
        );
        for forbidden in [body_sentinel, key_sentinel, "\"", "JSON input"] {
            assert!(!message.contains(forbidden), "{message}");
        }
        assert!(error.cause.is_none());
    }

    #[test]
    fn an_id_with_path_or_query_characters_is_sent_as_one_encoded_path_segment() {
        // IntervalsClientTest.`an id with path or query characters is sent as one encoded path
        // segment` (parameterized over five ids)
        for id in [
            "i1/../../athlete/i2/workouts/5?",
            "i1?limit=1",
            "i1#x",
            "i1/folders",
            "i 1",
        ] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );
            server.on_json("GET", "/athlete/[^/]+/folders", 200, "[]");
            server.on_json("PUT", "/athlete/[^/]+/workouts/42", 200, r#"{"id":42}"#);

            block_on(client.get_folders(id)).unwrap();
            block_on(client.update_workout(
                id,
                42,
                &WorkoutUpdateDto {
                    name: "Easy".to_string(),
                    description: Some("x".to_string()),
                    day: None,
                },
            ))
            .unwrap();

            let requests = server.requests();
            let get: Vec<&str> = requests[0].path.split('/').collect();
            let put: Vec<&str> = requests[1].path.split('/').collect();
            assert_eq!(vec!["", "athlete", get[2], "folders"], get);
            assert_eq!(vec!["", "athlete", put[2], "workouts", "42"], put);
            assert_eq!(
                vec![id, id],
                vec![decode_url_part(get[2]), decode_url_part(put[2])]
            );
            for request in &requests {
                assert!(request.query.is_empty(), "{:?}", request.query);
            }
        }
    }

    #[test]
    fn an_empty_or_dot_only_id_is_rejected_before_any_request() {
        // IntervalsClientTest.`an empty or dot-only id is rejected before any request`
        // (parameterized over "", ".", ".."); Kotlin's `require` throws
        // IllegalArgumentException, the mirror returns an error rather than panicking (module doc).
        for id in ["", ".", ".."] {
            let server = FakeServer::new();
            let client = test_client(
                &server,
                TEST_API_KEY,
                Box::new(|_| {}),
                Arc::new(Mutex::new(Vec::new())),
            );

            let get_error = block_on(client.get_folders(id)).expect_err("an invalid id");
            let post_error = block_on(client.create_folder(
                id,
                &FolderCreateDto {
                    r#type: "Run".to_string(),
                    name: "P".to_string(),
                    start_date_local: "x".to_string(),
                    activity_types: vec![],
                    workout_targets: vec![],
                    description: None,
                    starting_ctl: None,
                    starting_atl: None,
                },
            ))
            .expect_err("an invalid id");

            for error in [get_error, post_error] {
                assert_eq!(format!("Invalid intervals.icu id: \"{id}\""), error.message);
                assert_eq!(None, error.status);
            }
            assert!(server.requests().is_empty());
        }
    }

    #[test]
    fn a_body_the_dtos_refuse_to_encode_is_an_error_before_any_request() {
        // Kotlin's encoder throws a SerializationException for a non-finite threshold pace; a
        // panic here would abort the Wasm module (review A9).
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        for pace in [f64::NAN, f64::INFINITY] {
            let error = block_on(client.update_sport_settings(ATHLETE, 12, pace))
                .expect_err("a non-finite threshold pace does not encode");
            assert!(
                error.message.starts_with(
                    "PUT /athlete/i900001/sport-settings/12 not sent: SerializationException"
                ),
                "{}",
                error.message
            );
        }
        assert!(server.requests().is_empty());
    }

    /// The client and everything it holds can move to, and be shared with, a Tauri async command
    /// (review A2); this is a compile-time check.
    #[cfg(not(target_arch = "wasm32"))]
    #[test]
    fn the_client_and_its_errors_are_send_and_sync() {
        fn assert_send_sync<T: Send + Sync>() {}
        fn assert_send<T: Send>(_: &T) {}
        assert_send_sync::<IntervalsClient>();
        assert_send_sync::<IntervalsApiException>();
        assert_send_sync::<crate::credentials::SecretStoreException>();
        assert_send_sync::<crate::preferences_access::PreferencesAccessException>();
        assert_send_sync::<RetryDelay>();
        assert_send_sync::<Logger>();
        assert_send_sync::<Box<dyn Transport>>();
        assert_send_sync::<Box<dyn Platform>>();
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        // The futures a command awaits are Send.
        assert_send(&client.get_folders(OWNER));
        assert_send(&client.get_athlete(ATHLETE));
        assert_send(&client.create_folder(
            OWNER,
            &FolderCreateDto {
                r#type: "Run".to_string(),
                name: "P".to_string(),
                start_date_local: "2027-03-01T00:00:00".to_string(),
                activity_types: vec![],
                workout_targets: vec![],
                description: None,
                starting_ctl: None,
                starting_atl: None,
            },
        ));
    }

    #[test]
    fn activities_page_backwards_from_the_oldest_start_date_stop_on_a_short_page_and_are_deduplicated(
    ) {
        // IntervalsClientTest.`activities page backwards from the oldest start date, stop on a
        // short page and are deduplicated`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let path = "/athlete/i900001/activities";
        server.on_json(
            "GET",
            path,
            200,
            &activities(&[("a5", "2026-03-05T07:00:00"), ("a4", "2026-03-04T07:00:00")]),
        );
        // The cursor date is inclusive, so the boundary activity a4 comes back on the next page.
        // This page is not sorted, so the cursor must be its oldest start date (a3), not its last
        // item.
        server.on_json(
            "GET",
            path,
            200,
            &activities(&[("a3", "2026-03-03T07:00:00"), ("a4", "2026-03-04T07:00:00")]),
        );
        server.on_json(
            "GET",
            path,
            200,
            &activities(&[("a2", "2026-03-02T07:00:00")]),
        );

        let result =
            block_on(client.get_activities(ATHLETE, "2026-01-01", "2026-03-31", 2)).unwrap();

        assert_eq!(
            vec!["a5", "a4", "a3", "a2"],
            result
                .iter()
                .map(|activity| activity.id.as_str())
                .collect::<Vec<_>>()
        );
        let queries: Vec<BTreeMap<String, String>> =
            server.requests().iter().map(query_map).collect();
        assert_eq!(3, queries.len());
        assert_eq!(
            vec!["2026-03-31", "2026-03-04T07:00:00", "2026-03-03T07:00:00"],
            queries
                .iter()
                .map(|query| query["newest"].as_str())
                .collect::<Vec<_>>()
        );
        for query in &queries {
            assert_eq!("2026-01-01", query["oldest"]);
            assert_eq!("2", query["limit"]);
        }
    }

    #[test]
    fn a_full_last_page_is_followed_by_one_empty_page() {
        // IntervalsClientTest.`a full last page is followed by one empty page`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        let path = "/athlete/i900001/activities";
        server.on_json(
            "GET",
            path,
            200,
            &activities(&[("a2", "2026-03-02T07:00:00"), ("a1", "2026-03-01T07:00:00")]),
        );
        server.on_json("GET", path, 200, "[]");

        let result =
            block_on(client.get_activities(ATHLETE, "2026-01-01", "2026-03-31", 2)).unwrap();

        assert_eq!(
            vec!["a2", "a1"],
            result
                .iter()
                .map(|activity| activity.id.as_str())
                .collect::<Vec<_>>()
        );
        assert_eq!(2, server.requests().len());
    }

    #[test]
    fn workouts_from_other_folders_are_dropped() {
        // IntervalsClientTest.`workouts from other folders are dropped`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001/workouts",
            200,
            r#"[{"id":3,"folder_id":7,"day":2,"name":"Tempo"},
                {"id":2,"folder_id":8,"day":0,"name":"Other folder"},
                {"id":1,"folder_id":7,"day":0,"name":"Easy"},
                {"id":4,"day":1,"name":"No folder"}]"#,
        );

        let workouts = block_on(client.get_workouts(ATHLETE, 7)).unwrap();

        assert_eq!(
            vec![1, 3],
            workouts
                .iter()
                .map(|workout| workout.id)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            Some("7"),
            query_value(&single(server.requests()), "folderId")
        );
    }

    #[test]
    fn activity_details_are_fetched_with_intervals_in_chunks_of_40_ids() {
        // IntervalsClientTest.`activity details are fetched with intervals in chunks of 40 ids`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "GET",
            "/athlete/i900001/activities/.+",
            Arc::new(|request| {
                let ids = ids_in_path(&request.path);
                let body = ids
                    .iter()
                    .map(|id| format!(r#"{{"id":"{id}"}}"#))
                    .collect::<Vec<_>>()
                    .join(",");
                Ok(TransportResponse {
                    status: 200,
                    body: format!("[{body}]"),
                })
            }),
        );
        let ids: Vec<String> = (1..=45).map(|n| format!("a{n}")).collect();

        let details = block_on(client.get_activity_details(ATHLETE, &ids)).unwrap();

        assert_eq!(
            ids,
            details
                .iter()
                .map(|detail| detail.id.clone())
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![40, 5],
            server
                .requests()
                .iter()
                .map(|request| ids_in_path(&request.path).len())
                .collect::<Vec<_>>()
        );
        for request in &server.requests() {
            assert_eq!(Some("true"), query_value(request, "intervals"));
        }
    }

    #[test]
    fn wellness_keeps_only_numeric_fields_keyed_by_name() {
        // IntervalsClientTest.`wellness keeps only numeric fields keyed by name`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "GET",
            "/athlete/i900001/wellness",
            200,
            r#"[{"id":"2026-03-01","restingHR":48,"injury":2.0,"comments":"ok","sleepSecs":null},
                {"id":"2026-03-02","restingHR":null,"injury":null}]"#,
        );

        let wellness = block_on(client.get_wellness(ATHLETE, "2026-03-01", "2026-03-02")).unwrap();

        assert_eq!(
            vec![
                WellnessDto {
                    date: "2026-03-01".to_string(),
                    values: BTreeMap::from([
                        ("restingHR".to_string(), 48.0),
                        ("injury".to_string(), 2.0),
                    ]),
                },
                WellnessDto {
                    date: "2026-03-02".to_string(),
                    values: BTreeMap::new(),
                },
            ],
            wellness
        );
    }

    // IntervalsClientWriteTest:
    fn posts(server: &FakeServer) -> Vec<RecordedRequest> {
        server
            .requests()
            .into_iter()
            .filter(|request| request.method == "POST")
            .collect()
    }

    #[test]
    fn a_failed_folder_post_returns_the_folder_found_by_name_on_re_list_without_re_posting() {
        // IntervalsClientWriteTest.`a failed folder POST returns the folder found by name on re-list
        // without re-posting`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        server.on_json("POST", FOLDERS, 503, "{}");
        server.on_json(
            "GET",
            FOLDERS,
            200,
            r#"[{"id":5,"name":"Other"},{"id":700,"name":"Test Plan"}]"#,
        );

        let folder = block_on(client.create_folder(OWNER, &folder_body())).unwrap();

        assert_eq!(folder_dto(FOLDER_ID, "Test Plan"), folder);
        assert_eq!(1, posts(&server).len());
        // The re-list waits out the first backoff so a POST the server is still committing becomes
        // visible.
        assert_eq!(vec![2000], *delays.lock().unwrap());
    }

    #[test]
    fn a_failed_workout_post_returns_the_workout_with_the_same_folder_day_and_name_without_re_posting(
    ) {
        // IntervalsClientWriteTest.`a failed workout POST returns the workout with the same folder,
        // day and name without re-posting`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "POST",
            WORKOUTS,
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json(
            "GET",
            WORKOUTS,
            200,
            r#"[{"id":29,"folder_id":700,"day":2,"name":"Easy"},
                {"id":30,"folder_id":700,"day":3,"name":"Tempo"},
                {"id":31,"folder_id":99,"day":2,"name":"Tempo"},
                {"id":32,"folder_id":700,"day":2,"name":"Tempo"}]"#,
        );

        let workout = block_on(client.create_workout(OWNER, &workout_body())).unwrap();

        assert_eq!(32, workout.id);
        assert_eq!(1, posts(&server).len());
    }

    #[test]
    fn a_folder_post_is_re_sent_while_re_list_finds_no_match_up_to_5_posts() {
        // IntervalsClientWriteTest.`a folder POST is re-sent while re-list finds no match, up to 5
        // POSTs`
        let server = FakeServer::new();
        let delays = Arc::new(Mutex::new(Vec::new()));
        let client = test_client(&server, TEST_API_KEY, Box::new(|_| {}), Arc::clone(&delays));
        server.on_json("POST", FOLDERS, 502, "{}");
        server.on_json("GET", FOLDERS, 200, r#"[{"id":5,"name":"Other"}]"#);

        let error = block_on(client.create_folder(OWNER, &folder_body())).unwrap_err();

        assert_eq!(MAX_ATTEMPTS, posts(&server).len());
        assert_eq!("POST", error.method);
        assert_eq!(FOLDERS, error.path);
        assert_eq!(Some(502), error.status);
        // Every failed POST, the last one included, is followed by a backoff and then a re-list.
        let alternation: Vec<&str> = (0..MAX_ATTEMPTS).flat_map(|_| ["POST", "GET"]).collect();
        assert_eq!(
            alternation,
            server
                .requests()
                .iter()
                .map(|request| request.method.as_str())
                .collect::<Vec<_>>()
        );
        assert_eq!(vec![2000, 4000, 6000, 8000, 10000], *delays.lock().unwrap());
    }

    #[test]
    fn every_failed_post_is_followed_by_a_backoff_and_then_a_re_list_and_a_later_match_is_returned()
    {
        // IntervalsClientWriteTest.`every failed POST is followed by a backoff and then a re-list,
        // and a later match is returned`
        let server = FakeServer::new();
        let timeline = Arc::new(Mutex::new(Vec::new()));
        let wait_timeline = Arc::clone(&timeline);
        let log_timeline = Arc::clone(&timeline);
        let client = IntervalsClient::new(
            Box::new(server.clone()),
            ApiCredentials::new(TEST_API_KEY.to_string(), false),
            BASE_URL.to_string(),
            Box::new(move |millis| {
                wait_timeline.lock().unwrap().push(format!("wait {millis}"));
                Box::pin(std::future::ready(()))
            }),
            Box::new(move |line| {
                log_timeline.lock().unwrap().push(
                    line.split(" ->")
                        .next()
                        .unwrap_or(line.as_str())
                        .to_string(),
                )
            }),
            Box::new(DesktopPlatform),
        );
        server.on_json("POST", FOLDERS, 503, "{}");
        server.on_json("GET", FOLDERS, 200, r#"[{"id":5,"name":"Other"}]"#);
        server.on_json("GET", FOLDERS, 200, r#"[{"id":5,"name":"Other"}]"#);
        server.on_json(
            "GET",
            FOLDERS,
            200,
            r#"[{"id":5,"name":"Other"},{"id":700,"name":"Test Plan"}]"#,
        );

        let folder = block_on(client.create_folder(OWNER, &folder_body())).unwrap();

        assert_eq!(folder_dto(FOLDER_ID, "Test Plan"), folder);
        assert_eq!(3, posts(&server).len());
        assert_eq!(
            vec![
                "POST /athlete/i900001/folders",
                "wait 2000",
                "GET /athlete/i900001/folders",
                "POST /athlete/i900001/folders",
                "wait 4000",
                "GET /athlete/i900001/folders",
                "POST /athlete/i900001/folders",
                "wait 6000",
                "GET /athlete/i900001/folders",
            ],
            *timeline.lock().unwrap()
        );
    }

    #[test]
    fn a_workout_post_is_re_sent_after_an_unmatched_re_list_and_its_success_is_returned() {
        // IntervalsClientWriteTest.`a workout POST is re-sent after an unmatched re-list and its
        // success is returned`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("POST", WORKOUTS, 503, "{}");
        server.on_json(
            "POST",
            WORKOUTS,
            200,
            r#"{"id":40,"folder_id":700,"day":2,"name":"Tempo"}"#,
        );
        server.on_json("GET", WORKOUTS, 200, "[]");

        let body = workout_body();
        let workout = block_on(client.create_workout(OWNER, &body)).unwrap();

        assert_eq!(40, workout.id);
        assert_eq!(2, posts(&server).len());
        let expected = serde_json::to_string(&body).unwrap();
        for post in posts(&server) {
            assert_eq!(expected, post.body);
        }
    }

    #[test]
    fn a_non_retryable_post_status_throws_at_once_without_a_re_list() {
        // IntervalsClientWriteTest.`a non-retryable POST status throws at once without a re-list`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("POST", FOLDERS, 400, "{}");

        let error = block_on(client.create_folder(OWNER, &folder_body())).unwrap_err();

        assert_eq!(Some(400), error.status);
        assert_eq!(
            vec!["POST"],
            server
                .requests()
                .iter()
                .map(|request| request.method.as_str())
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn an_exhausted_re_list_fails_naming_the_post_path() {
        // IntervalsClientWriteTest.`an exhausted re-list fails naming the POST path`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("POST", FOLDERS, 503, "{}");
        server.on_json("GET", FOLDERS, 503, "{}");

        let error = block_on(client.create_folder(OWNER, &folder_body())).unwrap_err();

        assert_eq!("POST", error.method);
        assert_eq!(FOLDERS, error.path);
        assert_eq!(1, posts(&server).len());
        assert_eq!(
            MAX_ATTEMPTS,
            server
                .requests()
                .iter()
                .filter(|request| request.method == "GET")
                .count()
        );
        // The format is pinned by the oracle source: the POST's own summary, then the re-list's
        // exception, which ran its own retry loop to exhaustion.
        assert_eq!(
            "POST /athlete/i900001/folders failed: HTTP 503; duplicate check failed: GET /athlete/i900001/folders failed after 5 attempts: HTTP 503",
            error.message
        );
    }

    #[test]
    fn apply_sends_exactly_the_training_plan_id_and_start_date() {
        // IntervalsClientWriteTest.`apply sends exactly the training plan id and start date`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "PUT",
            "/athlete/i900002/training-plan",
            200,
            r#"{"training_plan_id":700}"#,
        );

        let plan =
            block_on(client.apply_training_plan(WRITE_ATHLETE, FOLDER_ID, "2026-01-05")).unwrap();

        assert_eq!(Some(FOLDER_ID), plan.training_plan_id);
        let write = single(server.writes());
        assert_eq!("PUT", write.method);
        assert_eq!(
            serde_json::json!({"training_plan_id": FOLDER_ID, "training_plan_start_date": "2026-01-05"}),
            serde_json::from_str::<Value>(&write.body).unwrap()
        );
    }

    #[test]
    fn move_ac_137_an_event_update_puts_exactly_the_fields_sent_to_one_event_by_id_with_no_query() {
        // IntervalsClientWriteTest.`move AC 137 an event update PUTs exactly the fields sent to one
        // event by id, with no query`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "PUT",
            "/athlete/i900002/events/77",
            200,
            r#"{"id":77,"category":"WORKOUT","start_date_local":"x"}"#,
        );

        let event = block_on(client.update_event(
            WRITE_ATHLETE,
            77,
            &EventUpdateDto {
                start_date_local: Some("2026-01-07T00:00:00".to_string()),
                end_date_local: None,
                name: None,
                description: None,
                plan_folder_id: Some(FOLDER_ID),
                plan_workout_id: Some(9),
            },
        ))
        .unwrap();

        assert_eq!(77, event.id);
        let write = single(server.writes());
        assert_eq!(
            "PUT /athlete/i900002/events/77",
            format!("{} {}", write.method, write.path)
        );
        assert!(write.query.is_empty());
        assert_eq!(
            serde_json::json!({
                "start_date_local": "2026-01-07T00:00:00",
                "plan_folder_id": FOLDER_ID,
                "plan_workout_id": 9,
            }),
            serde_json::from_str::<Value>(&write.body).unwrap()
        );
    }

    #[test]
    fn move_ac_77_a_workout_update_sends_its_day_only_when_moving_it_and_leaves_out_a_missing_description(
    ) {
        // IntervalsClientWriteTest.`move AC 77 a workout update sends its day only when moving it,
        // and leaves out a missing description`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("PUT", "/athlete/i900001/workouts/42", 200, r#"{"id":42}"#);

        block_on(client.update_workout(
            OWNER,
            42,
            &WorkoutUpdateDto {
                name: "Easy".to_string(),
                description: None,
                day: Some(3),
            },
        ))
        .unwrap();
        block_on(client.update_workout(
            OWNER,
            42,
            &WorkoutUpdateDto {
                name: "Easy".to_string(),
                description: Some("- 5km Z2 Pace".to_string()),
                day: None,
            },
        ))
        .unwrap();

        assert_eq!(
            vec![
                serde_json::json!({"name": "Easy", "day": 3}),
                serde_json::json!({"name": "Easy", "description": "- 5km Z2 Pace"}),
            ],
            server
                .writes()
                .iter()
                .map(|write| serde_json::from_str::<Value>(&write.body).unwrap())
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn availability_ac_93_and_125_the_removals_send_one_event_or_one_workout_by_id_with_no_query_and_no_body(
    ) {
        // IntervalsClientWriteTest.`availability AC 93 and 125 the removals send one event or one
        // workout by id, with no query and no body`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json("DELETE", "/athlete/i900002/events/77", 200, "{}");
        server.on_json("DELETE", "/athlete/i900001/workouts/42", 200, "{}");

        block_on(client.delete_event(WRITE_ATHLETE, 77)).unwrap();
        block_on(client.delete_workout(OWNER, 42)).unwrap();

        assert_eq!(
            vec![
                "DELETE /athlete/i900002/events/77",
                "DELETE /athlete/i900001/workouts/42",
            ],
            server
                .writes()
                .iter()
                .map(|write| format!("{} {}", write.method, write.path))
                .collect::<Vec<_>>()
        );
        assert!(server
            .writes()
            .iter()
            .all(|write| write.query.is_empty() && write.body.is_empty()));
    }

    #[test]
    fn availability_ac_20_to_23_and_126_to_127_an_availability_event_is_posted_or_put_by_id_with_no_query_as_encoded(
    ) {
        // IntervalsClientWriteTest.`availability AC 20 to 23 and 126 to 127 an availability event
        // is POSTed or PUT by id with no query, as encoded`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on_json(
            "POST",
            "/athlete/i900002/events",
            200,
            r#"{"id":88,"category":"SICK","start_date_local":"x"}"#,
        );
        server.on_json(
            "PUT",
            "/athlete/i900002/events/88",
            200,
            r#"{"id":88,"category":"HOLIDAY","start_date_local":"x"}"#,
        );
        let body = AvailabilityEventDto {
            category: AvailabilityCategory::Sick,
            start_date_local: "2026-12-07T00:00:00".to_string(),
            end_date_local: "2026-12-10T00:00:00".to_string(),
            name: "Sick".to_string(),
            training_availability: "LIMITED".to_string(),
            max_training_time: Some(serde_json::json!(2700)),
            description: None,
            external_id: None,
        };

        assert_eq!(
            88,
            block_on(client.create_availability_event(WRITE_ATHLETE, &body, &BTreeSet::new()))
                .unwrap()
                .id
        );
        block_on(client.update_availability_event(
            WRITE_ATHLETE,
            88,
            &AvailabilityEventDto {
                category: AvailabilityCategory::Holiday,
                training_availability: "NORMAL".to_string(),
                max_training_time: Some(Value::Null),
                description: Some(String::new()),
                ..body.clone()
            },
        ))
        .unwrap();

        assert_eq!(
            vec![
                "POST /athlete/i900002/events",
                "PUT /athlete/i900002/events/88",
            ],
            server
                .writes()
                .iter()
                .map(|write| format!("{} {}", write.method, write.path))
                .collect::<Vec<_>>()
        );
        assert!(server.writes().iter().all(|write| write.query.is_empty()));
        assert_eq!(
            vec![
                r#"{"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00","name":"Sick","training_availability":"LIMITED","max_training_time":2700}"#,
                r#"{"category":"HOLIDAY","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00","name":"Sick","training_availability":"NORMAL","max_training_time":null,"description":""}"#,
            ],
            server
                .writes()
                .iter()
                .map(|write| write.body.as_str())
                .collect::<Vec<_>>()
        );
        // JSON null is sent as such, not left out (AC 37).
        assert!(server
            .writes()
            .last()
            .unwrap()
            .body
            .contains("\"max_training_time\":null"));
    }

    #[test]
    fn availability_a_failed_availability_post_returns_the_event_found_on_its_first_day_without_re_posting(
    ) {
        // IntervalsClientWriteTest.`availability a failed availability POST returns the event found
        // on its first day without re-posting`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "POST",
            "/athlete/i900002/events",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json(
            "GET",
            "/athlete/i900002/events",
            200,
            r#"[{"id":5,"category":"NOTE","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00","name":"Sick"},
                {"id":6,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00",
                 "name":"Sick","training_availability":"UNAVAILABLE"}]"#,
        );
        let body = AvailabilityEventDto {
            category: AvailabilityCategory::Sick,
            start_date_local: "2026-12-07T00:00:00".to_string(),
            end_date_local: "2026-12-08T00:00:00".to_string(),
            name: "Sick".to_string(),
            training_availability: "UNAVAILABLE".to_string(),
            max_training_time: None,
            description: None,
            external_id: None,
        };

        assert_eq!(
            6,
            block_on(client.create_availability_event(WRITE_ATHLETE, &body, &BTreeSet::new()))
                .unwrap()
                .id
        );
        assert_eq!(1, posts(&server).len());
        assert_eq!(
            BTreeMap::from([
                ("oldest".to_string(), "2026-12-07".to_string()),
                ("newest".to_string(), "2026-12-07".to_string()),
            ]),
            query_map(&server.requests().last().unwrap().clone())
        );
    }

    #[test]
    fn availability_sec_1_a_failed_post_is_re_sent_rather_than_answered_by_an_event_there_before_it_or_differing_in_note_or_cap(
    ) {
        // IntervalsClientWriteTest.`availability SEC-1 a failed POST is re-sent rather than answered
        // by an event there before it or differing in note or cap`
        let server = FakeServer::new();
        let client = test_client(
            &server,
            TEST_API_KEY,
            Box::new(|_| {}),
            Arc::new(Mutex::new(Vec::new())),
        );
        server.on(
            "POST",
            "/athlete/i900002/events",
            Arc::new(|_| {
                Err(TransportFailure {
                    kind: "IOException".to_string(),
                    message: "connection reset".to_string(),
                })
            }),
        );
        server.on_json(
            "POST",
            "/athlete/i900002/events",
            200,
            r#"{"id":9,"category":"SICK","start_date_local":"x"}"#,
        );
        let same = r#""category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00","name":"Sick","#;
        server.on_json(
            "GET",
            "/athlete/i900002/events",
            200,
            &[
                format!(r#"[{{"id":6,{same}"training_availability":"LIMITED","max_training_time":2700,"description":"Flu"}},"#),
                format!(r#"{{"id":7,{same}"training_availability":"LIMITED","max_training_time":1800,"description":"Flu"}},"#),
                format!(r#"{{"id":8,{same}"training_availability":"LIMITED","max_training_time":2700,"description":"Cold"}}]"#),
            ]
            .concat(),
        );
        let body = AvailabilityEventDto {
            category: AvailabilityCategory::Sick,
            start_date_local: "2026-12-07T00:00:00".to_string(),
            end_date_local: "2026-12-08T00:00:00".to_string(),
            name: "Sick".to_string(),
            training_availability: "LIMITED".to_string(),
            max_training_time: Some(serde_json::json!(2700)),
            description: Some("Flu".to_string()),
            external_id: None,
        };

        // Event 6 matches every field, but was there before the POST.
        assert_eq!(
            9,
            block_on(client.create_availability_event(WRITE_ATHLETE, &body, &BTreeSet::from([6]),))
                .unwrap()
                .id
        );
        assert_eq!(2, posts(&server).len());
    }
}
