//! Portable, read-only account access — `AthleteReads.kt`.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use chrono::{DateTime, Duration, NaiveDate, Utc};
use runningcoach_data::dtos::{AthleteDto, TrainingPlanDto};
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::intervals_auth::ConnectionStatus;
use runningcoach_data::intervals_client::{IntervalsClient, ACTIVITY_PAGE_LIMIT};
use runningcoach_data::maybe_send::SharedFn;
use runningcoach_domain::analytics::PEAK_WEEK_LOOKBACK_WEEKS;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::calendar_span::READ_LOOKBACK_DAYS;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::wellness::WellnessRecord;

use crate::athlete_clock::athlete_date_at_or_fallback;
use crate::athlete_selection::{AthleteSelection, AthleteSelectionChanges, AthleteSelectionError};
use crate::dto_mapping;
use crate::MappingError;

/// A client or mapping failure from a read. Neither is recovered, reclassified, or discarded.
#[derive(Debug)]
pub enum AthleteReadError {
    Client(IntervalsApiException),
    Mapping(MappingError),
}

impl std::fmt::Display for AthleteReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Client(error) => error.fmt(f),
            Self::Mapping(error) => error.fmt(f),
        }
    }
}

impl std::error::Error for AthleteReadError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Client(error) => Some(error),
            Self::Mapping(error) => Some(error),
        }
    }
}

impl From<IntervalsApiException> for AthleteReadError {
    fn from(error: IntervalsApiException) -> Self {
        Self::Client(error)
    }
}

impl From<MappingError> for AthleteReadError {
    fn from(error: MappingError) -> Self {
        Self::Mapping(error)
    }
}

/// Portable, read-only account access. The caller owns the client through its shared handle.
pub struct AthleteReads {
    client: Arc<IntervalsClient>,
    pub owner_id: String,
    selection: AthleteSelection,
    now: Box<SharedFn<(), DateTime<Utc>>>,
    fallback_date: Box<SharedFn<DateTime<Utc>, NaiveDate>>,
}

impl AthleteReads {
    #[cfg(not(target_arch = "wasm32"))]
    pub fn try_new(
        client: Arc<IntervalsClient>,
        owner_id: &str,
        athlete_ids: Vec<String>,
        now: impl Fn() -> DateTime<Utc> + Send + Sync + 'static,
        fallback_date: impl Fn(DateTime<Utc>) -> NaiveDate + Send + Sync + 'static,
    ) -> Result<Self, AthleteSelectionError> {
        Self::from_parts(
            client,
            owner_id,
            athlete_ids,
            Box::new(move |()| now()),
            Box::new(fallback_date),
        )
    }

    #[cfg(target_arch = "wasm32")]
    pub fn try_new(
        client: Arc<IntervalsClient>,
        owner_id: &str,
        athlete_ids: Vec<String>,
        now: impl Fn() -> DateTime<Utc> + 'static,
        fallback_date: impl Fn(DateTime<Utc>) -> NaiveDate + 'static,
    ) -> Result<Self, AthleteSelectionError> {
        Self::from_parts(
            client,
            owner_id,
            athlete_ids,
            Box::new(move |()| now()),
            Box::new(fallback_date),
        )
    }

    #[cfg(not(target_arch = "wasm32"))]
    pub fn new(
        client: Arc<IntervalsClient>,
        owner_id: &str,
        athlete_ids: Vec<String>,
        now: impl Fn() -> DateTime<Utc> + Send + Sync + 'static,
        fallback_date: impl Fn(DateTime<Utc>) -> NaiveDate + Send + Sync + 'static,
    ) -> Self {
        Self::try_new(client, owner_id, athlete_ids, now, fallback_date)
            .unwrap_or_else(|error| panic!("{error}"))
    }

    #[cfg(target_arch = "wasm32")]
    pub fn new(
        client: Arc<IntervalsClient>,
        owner_id: &str,
        athlete_ids: Vec<String>,
        now: impl Fn() -> DateTime<Utc> + 'static,
        fallback_date: impl Fn(DateTime<Utc>) -> NaiveDate + 'static,
    ) -> Self {
        Self::try_new(client, owner_id, athlete_ids, now, fallback_date)
            .unwrap_or_else(|error| panic!("{error}"))
    }

    fn from_parts(
        client: Arc<IntervalsClient>,
        owner_id: &str,
        athlete_ids: Vec<String>,
        now: Box<SharedFn<(), DateTime<Utc>>>,
        fallback_date: Box<SharedFn<DateTime<Utc>, NaiveDate>>,
    ) -> Result<Self, AthleteSelectionError> {
        Ok(Self {
            client,
            owner_id: owner_id.to_string(),
            selection: AthleteSelection::try_new(owner_id, athlete_ids)?,
            now,
            fallback_date,
        })
    }

    pub fn client(&self) -> &IntervalsClient {
        &self.client
    }

    pub fn shared_client(&self) -> Arc<IntervalsClient> {
        Arc::clone(&self.client)
    }

    pub fn athletes(&self) -> Vec<String> {
        self.selection.athletes()
    }

    pub fn status(&self) -> ConnectionStatus {
        self.client.status()
    }

    pub fn athlete_ids(&self) -> Vec<String> {
        self.selection.athlete_ids()
    }

    pub fn selected_athlete_id(&self) -> String {
        self.selection.selected_athlete_id()
    }

    pub fn selection_epoch(&self) -> i64 {
        self.selection.selection_epoch()
    }

    pub fn selection_changes(&self) -> AthleteSelectionChanges {
        self.selection.selection_changes()
    }

    pub fn select(&self, athlete_id: &str) -> Result<(), AthleteSelectionError> {
        self.selection.select(athlete_id)
    }

    pub fn set_coached<I, S>(&self, coached_ids: I)
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        self.selection.set_coached(coached_ids);
    }

    pub async fn athlete(&self, athlete_id: &str) -> Result<AthleteDto, AthleteReadError> {
        Ok(self.client.get_athlete(athlete_id).await?)
    }

    pub async fn training_plan(
        &self,
        athlete_id: &str,
    ) -> Result<TrainingPlanDto, AthleteReadError> {
        Ok(self.client.get_training_plan(athlete_id).await?)
    }

    pub fn today(&self, plan: &TrainingPlanDto) -> NaiveDate {
        let instant = (self.now)(());
        let fallback = (self.fallback_date)(instant);
        athlete_date_at_or_fallback(plan.timezone.as_deref(), instant, fallback)
    }

    pub async fn activities(
        &self,
        oldest: NaiveDate,
        newest: NaiveDate,
        with_intervals_for: &BTreeSet<String>,
        athlete_id: &str,
    ) -> Result<Vec<RunActivity>, AthleteReadError> {
        let activities = self
            .client
            .get_activities(
                athlete_id,
                &oldest.to_string(),
                &newest.to_string(),
                ACTIVITY_PAGE_LIMIT,
            )
            .await?;
        let detail_ids: Vec<String> = activities
            .iter()
            .map(|activity| activity.id.clone())
            .filter(|id| with_intervals_for.contains(id))
            .collect();
        let details = if detail_ids.is_empty() {
            BTreeMap::new()
        } else {
            self.client
                .get_activity_details(athlete_id, &detail_ids)
                .await?
                .into_iter()
                .map(|detail| (detail.id.clone(), detail))
                .collect::<BTreeMap<_, _>>()
        };
        activities
            .iter()
            .map(|activity| {
                dto_mapping::activity(activity, details.get(&activity.id))
                    .map_err(AthleteReadError::from)
            })
            .collect()
    }

    /// Adds recorded intervals for the requested runs, preserving runs without a detail.
    pub async fn with_intervals(
        &self,
        runs: Vec<RunActivity>,
        ids: &BTreeSet<String>,
        athlete_id: &str,
    ) -> Result<Vec<RunActivity>, AthleteReadError> {
        let detail_ids: Vec<String> = runs
            .iter()
            .map(|run| run.id.clone())
            .filter(|id| ids.contains(id))
            .collect();
        if detail_ids.is_empty() {
            return Ok(runs);
        }
        let details = self
            .client
            .get_activity_details(athlete_id, &detail_ids)
            .await?
            .into_iter()
            .map(|detail| (detail.id.clone(), detail))
            .collect::<BTreeMap<_, _>>();
        Ok(runs
            .into_iter()
            .map(|mut run| {
                if let Some(detail) = details.get(&run.id) {
                    run.intervals = dto_mapping::intervals(Some(detail));
                }
                run
            })
            .collect())
    }

    pub async fn activities_before(
        &self,
        from: NaiveDate,
        today: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<RunActivity>, AthleteReadError> {
        let empty = BTreeSet::new();
        Ok(self
            .activities(
                monday_on_or_before(today) - Duration::weeks(PEAK_WEEK_LOOKBACK_WEEKS),
                from - Duration::days(1),
                &empty,
                athlete_id,
            )
            .await?
            .into_iter()
            .filter(|activity| activity.start_date_local.date() < from)
            .collect())
    }

    pub async fn wellness(
        &self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<WellnessRecord>, AthleteReadError> {
        self.client
            .get_wellness(athlete_id, &oldest.to_string(), &newest.to_string())
            .await?
            .iter()
            .map(dto_mapping::wellness)
            .collect::<Result<_, _>>()
            .map_err(AthleteReadError::from)
    }

    pub async fn events(
        &self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<CalendarEvent>, AthleteReadError> {
        self.client
            .get_events(
                athlete_id,
                &oldest.to_string(),
                &newest.to_string(),
                &BTreeSet::new(),
            )
            .await?
            .iter()
            .map(dto_mapping::event)
            .collect::<Result<_, _>>()
            .map_err(AthleteReadError::from)
    }

    pub async fn injury_events(
        &self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<CalendarEvent>, AthleteReadError> {
        let categories = ["INJURED", "SICK"]
            .into_iter()
            .map(str::to_string)
            .collect();
        self.client
            .get_events(
                athlete_id,
                &oldest.to_string(),
                &newest.to_string(),
                &categories,
            )
            .await?
            .iter()
            .map(dto_mapping::event)
            .collect::<Result<_, _>>()
            .map_err(AthleteReadError::from)
    }

    pub async fn events_with_lookback(
        &self,
        from: NaiveDate,
        to: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<CalendarEvent>, AthleteReadError> {
        self.events(from - Duration::days(READ_LOOKBACK_DAYS), to, athlete_id)
            .await
    }

    pub async fn events_overlapping(
        &self,
        from: NaiveDate,
        to: NaiveDate,
        athlete_id: &str,
    ) -> Result<Vec<CalendarEvent>, AthleteReadError> {
        let events = self.events_with_lookback(from, to, athlete_id).await?;
        Ok(calendar_event_ranges::overlapping(&events, from, to)
            .into_iter()
            .cloned()
            .collect())
    }

    pub async fn owner_folders(&self) -> Result<Vec<FolderSnapshot>, AthleteReadError> {
        self.client
            .get_folders(&self.owner_id)
            .await?
            .iter()
            .map(dto_mapping::folder)
            .collect::<Result<_, _>>()
            .map_err(AthleteReadError::from)
    }

    pub async fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> Result<Vec<PlanWorkout>, AthleteReadError> {
        self.client
            .get_workouts(&self.owner_id, folder_id)
            .await?
            .iter()
            .map(dto_mapping::workout)
            .collect::<Result<_, _>>()
            .map_err(AthleteReadError::from)
    }
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::sync::{Mutex, PoisonError};
    use std::task::{Context, Poll, Waker};

    use runningcoach_data::intervals_auth::ApiCredentials;
    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::transport_platform::{
        Platform, Transport, TransportFailure, TransportRequest, TransportResponse,
    };

    use super::*;

    #[derive(Clone, Default)]
    struct FakeTransport {
        requests: Arc<Mutex<Vec<RecordedRequest>>>,
        missing: Arc<Mutex<bool>>,
    }

    type RecordedRequest = (String, Vec<(String, String)>);

    impl FakeTransport {
        fn body(&self, request: &TransportRequest<'_>) -> String {
            if *self.missing.lock().unwrap_or_else(PoisonError::into_inner) {
                return String::new();
            }
            match request.url.as_str() {
                "https://test.invalid/athlete/runner" => r#"{"id":"runner"}"#.to_string(),
                "https://test.invalid/athlete/runner/training-plan" => {
                    r#"{"timezone":"Pacific/Auckland"}"#.to_string()
                }
                "https://test.invalid/athlete/runner/activities" => {
                    r#"[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run"}]"#
                        .to_string()
                }
                "https://test.invalid/athlete/runner/activities/a1" => {
                    r#"[{"id":"a1","icu_intervals":[]}]"#.to_string()
                }
                "https://test.invalid/athlete/coach/folders"
                | "https://test.invalid/athlete/coach/workouts"
                | "https://test.invalid/athlete/runner/wellness"
                | "https://test.invalid/athlete/runner/events" => "[]".to_string(),
                other => panic!("unexpected GET {other}"),
            }
        }
    }

    impl Transport for FakeTransport {
        fn send<'a>(
            &'a self,
            request: &'a TransportRequest<'a>,
        ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
            self.requests
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .push((request.url.clone(), request.query.clone()));
            let response = TransportResponse {
                status: if *self.missing.lock().unwrap_or_else(PoisonError::into_inner) {
                    404
                } else {
                    200
                },
                body: self.body(request),
            };
            Box::pin(std::future::ready(Ok(response)))
        }
    }

    struct FakePlatform;

    impl Platform for FakePlatform {
        fn outgoing_user_agent(&self) -> Option<String> {
            None
        }

        fn replay_uncertain_writes(&self) -> bool {
            false
        }
    }

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = Context::from_waker(Waker::noop());
        match future.as_mut().poll(&mut context) {
            Poll::Ready(output) => output,
            Poll::Pending => panic!("the read fake must not suspend"),
        }
    }

    fn reads(transport: FakeTransport) -> AthleteReads {
        let client = IntervalsClient::new(
            Box::new(transport),
            ApiCredentials::new("synthetic-key".to_string(), false),
            "https://test.invalid".to_string(),
            Box::new(|_| Box::pin(std::future::ready(()))),
            Box::new(|_| {}),
            Box::new(FakePlatform),
        );
        AthleteReads::new(
            Arc::new(client),
            "coach",
            vec!["coach".to_string(), "runner".to_string()],
            || {
                DateTime::parse_from_rfc3339("2027-03-04T05:30:00Z")
                    .unwrap()
                    .with_timezone(&Utc)
            },
            |instant| {
                instant
                    .with_timezone(&chrono_tz::America::Chicago)
                    .date_naive()
            },
        )
    }

    /// Mirrors `AthleteReadsTest.readsSelectedAthleteAndOwnerLibraryWithoutWrites`.
    #[test]
    fn reads_explicit_athlete_and_owner_library_without_writes() {
        let transport = FakeTransport::default();
        let reads = reads(transport.clone());
        reads.select("runner").expect("a roster athlete");
        let from = NaiveDate::from_ymd_opt(2027, 2, 1).unwrap();
        let to = NaiveDate::from_ymd_opt(2027, 3, 3).unwrap();

        let profile = block_on(reads.athlete("runner")).expect("the athlete");
        assert_eq!(profile.id, "runner");
        let plan = block_on(reads.training_plan("runner")).expect("the plan");
        assert_eq!(
            reads.today(&plan),
            NaiveDate::from_ymd_opt(2027, 3, 4).unwrap()
        );
        let intervals = BTreeSet::from(["a1".to_string()]);
        assert_eq!(
            block_on(reads.activities(from, to, &intervals, "runner"))
                .expect("activities")
                .iter()
                .map(|run| run.id.as_str())
                .collect::<Vec<_>>(),
            ["a1"]
        );
        block_on(reads.wellness(from, to, "runner")).expect("wellness");
        block_on(reads.events_overlapping(from, to, "runner")).expect("events");
        block_on(reads.owner_folders()).expect("folders");
        block_on(reads.folder_workouts(42)).expect("workouts");

        let requests = transport
            .requests
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        let event_query = requests
            .iter()
            .find(|(url, _)| url.ends_with("/athlete/runner/events"))
            .map(|(_, query)| query)
            .expect("the event request");
        assert!(event_query.contains(&("oldest".to_string(), "2026-02-01".to_string())));
        assert!(requests
            .iter()
            .any(|(url, query)| url.ends_with("/athlete/coach/workouts")
                && query.contains(&("folderId".to_string(), "42".to_string()))));
        assert!(requests
            .iter()
            .all(|(url, _)| !url.contains("/coach/activities")));
    }

    /// Mirrors `AthleteReadsTest.readFailuresAreNotPresentedAsEmptyResults`.
    #[test]
    fn read_failures_are_not_presented_as_empty_results() {
        let transport = FakeTransport::default();
        *transport.missing.lock().unwrap() = true;
        let reads = reads(transport);
        assert!(matches!(
            block_on(reads.owner_folders()),
            Err(AthleteReadError::Client(_))
        ));
    }
}
