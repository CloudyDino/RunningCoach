//! One connected account's shared session state.

use std::sync::{Arc, Mutex, MutexGuard};

use chrono::{DateTime, NaiveDate, Utc};
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync, SharedFn};
use runningcoach_domain::workout_model::DistanceUnit;

use crate::athlete_clock::{athlete_date_at, athlete_date_at_or_fallback};
use crate::athlete_reads::{AthleteReadError, AthleteReads};
use crate::athlete_selection::AthleteSelectionChanges;
use crate::connected_session::{
    ConnectedSession, ConnectionLifecycle, OwnerProfile, ReadStatus, SessionCommitToken,
    SessionReadError, SessionWork,
};
use crate::preferences_services::PreferencesServices;
use crate::selected_athlete_session::{
    AthleteSelectionSnapshot, SelectedAthleteSession, SelectionCommitToken, SelectionError,
};
use crate::write_coordinator::WriteAccess;

pub const DASHBOARD_WEEKS: u8 = 12;
pub const ATHLETE_ZONE_REQUIRED: &str = "Set your time zone in intervals.icu before editing.";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct SessionPolicy {
    pub athlete_zone_required: bool,
    pub loose_calendar_workout_edits: bool,
    pub loose_calendar_workout_recovery_required: bool,
}

type Now = SharedFn<(), DateTime<Utc>>;
type DeviceDate = SharedFn<DateTime<Utc>, NaiveDate>;

/// Shared connection state. Read-specific services register with `SessionGraph`; this type owns
/// the mapped reads, clock injection, preferences, cancellation, and one write gate.
pub struct AppSession {
    pub reads: AthleteReads,
    writes: Arc<dyn WriteAccess>,
    preferences: PreferencesServices,
    now: Arc<Now>,
    device_date: Arc<DeviceDate>,
    lifecycle: ConnectionLifecycle,
    shown_unit: Mutex<Option<DistanceUnit>>,
    pub policy: SessionPolicy,
}

impl AppSession {
    pub fn new<N, D>(
        reads: AthleteReads,
        writes: Arc<dyn WriteAccess>,
        preferences: PreferencesServices,
        now: N,
        device_date: D,
        policy: SessionPolicy,
        display_unit: Option<DistanceUnit>,
    ) -> Self
    where
        N: Fn() -> DateTime<Utc> + MaybeSend + MaybeSync + 'static,
        D: Fn(DateTime<Utc>) -> NaiveDate + MaybeSend + MaybeSync + 'static,
    {
        Self {
            reads,
            writes,
            preferences,
            now: Arc::new(move |()| now()),
            device_date: Arc::new(device_date),
            lifecycle: ConnectionLifecycle::new(),
            shown_unit: Mutex::new(display_unit),
            policy,
        }
    }

    pub fn owner_id(&self) -> &str {
        &self.reads.owner_id
    }

    pub fn now(&self) -> DateTime<Utc> {
        (self.now)(())
    }

    pub fn device_today(&self) -> NaiveDate {
        (self.device_date)(self.now())
    }

    pub fn show_distances_in(&self, unit: DistanceUnit) {
        *lock(&self.shown_unit) = Some(unit);
    }

    pub fn distance_unit(&self) -> Option<DistanceUnit> {
        *lock(&self.shown_unit)
    }

    pub fn preferences(&self) -> &PreferencesServices {
        &self.preferences
    }

    pub fn write_access(&self) -> Arc<dyn WriteAccess> {
        Arc::clone(&self.writes)
    }

    pub fn begin_work(&self) -> Option<SessionWork> {
        self.lifecycle.begin_work()
    }

    pub fn today(&self, plan: &runningcoach_data::dtos::TrainingPlanDto) -> NaiveDate {
        let now = self.now();
        athlete_date_at_or_fallback(plan.timezone.as_deref(), now, (self.device_date)(now))
    }

    pub fn athlete_today(
        &self,
        plan: &runningcoach_data::dtos::TrainingPlanDto,
    ) -> Option<NaiveDate> {
        athlete_date_at(plan.timezone.as_deref(), self.now())
    }

    pub fn verification_today(
        &self,
        plan: &runningcoach_data::dtos::TrainingPlanDto,
    ) -> Result<NaiveDate, SessionReadError> {
        if self.policy.athlete_zone_required {
            self.athlete_today(plan).ok_or(SessionReadError {
                kind: crate::connected_session::SessionReadErrorKind::Unavailable,
                status: None,
                message: ATHLETE_ZONE_REQUIRED,
            })
        } else {
            Ok(self.today(plan))
        }
    }

    pub async fn training_plan(
        &self,
        athlete_id: Option<&str>,
    ) -> Result<runningcoach_data::dtos::TrainingPlanDto, AthleteReadError> {
        let selected = self.selected_athlete_id();
        self.reads
            .training_plan(athlete_id.unwrap_or(&selected))
            .await
    }

    pub async fn athlete(
        &self,
        athlete_id: Option<&str>,
    ) -> Result<runningcoach_data::dtos::AthleteDto, AthleteReadError> {
        let selected = self.selected_athlete_id();
        self.reads.athlete(athlete_id.unwrap_or(&selected)).await
    }

    pub fn owner_profile(&self) -> BoxFuture<'_, OwnerProfile> {
        Box::pin(async move {
            let Some(work) = self.begin_work() else {
                return OwnerProfile {
                    form_as_percent: ReadStatus::Error(SessionReadError::cancelled()),
                };
            };
            let profile = OwnerProfile::load(self.reads.client(), self.owner_id()).await;
            if work.is_current() {
                profile
            } else {
                OwnerProfile {
                    form_as_percent: ReadStatus::Error(SessionReadError::cancelled()),
                }
            }
        })
    }

    /// Cancels, then waits until all connection-owned work guards are released. A false result
    /// leaves the coordinator open because an active athlete write prevented logout/replacement.
    pub async fn close_and_drain(&self) -> bool {
        if !self.close() {
            return false;
        }
        self.lifecycle.drain().await;
        true
    }
}

impl SelectedAthleteSession for AppSession {
    fn client(&self) -> &IntervalsClient {
        self.reads.client()
    }

    fn selected_athlete_id(&self) -> String {
        self.reads.selected_athlete_id()
    }

    fn selection_epoch(&self) -> i64 {
        self.reads.selection_epoch()
    }

    fn selection_snapshot(&self) -> AthleteSelectionSnapshot {
        AthleteSelectionSnapshot {
            athlete_ids: self.reads.athlete_ids(),
            selected_athlete_id: self.reads.selected_athlete_id(),
            epoch: self.reads.selection_epoch(),
        }
    }

    fn selection_changes(&self) -> AthleteSelectionChanges {
        self.reads.selection_changes()
    }

    fn selection_commit_token(&self) -> SelectionCommitToken {
        SelectionCommitToken {
            athlete_id: self.reads.selected_athlete_id(),
            epoch: self.reads.selection_epoch(),
        }
    }

    fn is_selection_current(&self, token: &SelectionCommitToken) -> bool {
        self.reads.selected_athlete_id() == token.athlete_id
            && self.reads.selection_epoch() == token.epoch
    }

    fn writes(&self) -> &dyn WriteAccess {
        self.writes.as_ref()
    }
}

impl ConnectedSession for AppSession {
    fn owner_id(&self) -> &str {
        AppSession::owner_id(self)
    }

    fn athlete_ids(&self) -> Vec<String> {
        self.reads.athlete_ids()
    }

    fn set_coached(&self, coached_ids: &[String]) -> Result<(), SelectionError> {
        self.reads.set_coached(coached_ids);
        Ok(())
    }

    fn select(&self, athlete_id: &str) -> Result<(), SelectionError> {
        self.reads.select(athlete_id)
    }

    fn owner_profile(&self) -> BoxFuture<'_, OwnerProfile> {
        AppSession::owner_profile(self)
    }

    fn connection_generation(&self) -> u64 {
        self.lifecycle.generation()
    }

    fn commit_token(&self) -> SessionCommitToken {
        SessionCommitToken::new(self.lifecycle.generation(), self.selection_commit_token())
    }

    fn is_commit_current(&self, token: &SessionCommitToken) -> bool {
        self.lifecycle.is_current(token) && self.is_selection_current(token.selection())
    }

    fn close(&self) -> bool {
        if !self.lifecycle.is_open() {
            return true;
        }
        if !self.writes.close() {
            return false;
        }
        self.lifecycle.cancel();
        true
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::task::{Context, Poll, Waker};

    use runningcoach_data::intervals_auth::ApiCredentials;
    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::preference_records::AppPreferences;
    use runningcoach_data::preferences_access::{PreferencesAccess, PreferencesAccessException};
    use runningcoach_data::reservation::ResourceSet;
    use runningcoach_data::transport_platform::{
        Platform, Transport, TransportFailure, TransportRequest, TransportResponse,
    };

    use crate::write_coordinator::WriteCoordinator;

    use super::*;

    struct NoNetwork;

    impl Transport for NoNetwork {
        fn send<'a>(
            &'a self,
            _request: &'a TransportRequest<'a>,
        ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
            Box::pin(std::future::ready(Err(TransportFailure {
                kind: "NoNetwork".to_string(),
                message: "test".to_string(),
            })))
        }
    }

    struct TestPlatform;

    impl Platform for TestPlatform {
        fn outgoing_user_agent(&self) -> Option<String> {
            None
        }

        fn replay_uncertain_writes(&self) -> bool {
            false
        }
    }

    struct Preferences;

    impl PreferencesAccess for Preferences {
        fn load_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            Box::pin(std::future::ready(Ok(AppPreferences::default())))
        }

        fn update_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
            transform: runningcoach_data::preferences_access::SharedPreferencesTransform,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            Box::pin(std::future::ready(Ok(transform(AppPreferences::default()))))
        }
    }

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = Context::from_waker(Waker::noop());
        loop {
            match future.as_mut().poll(&mut context) {
                Poll::Ready(value) => return value,
                Poll::Pending => std::thread::yield_now(),
            }
        }
    }

    fn instant(text: &str) -> DateTime<Utc> {
        DateTime::parse_from_rfc3339(text)
            .unwrap()
            .with_timezone(&Utc)
    }

    fn session(policy: SessionPolicy) -> AppSession {
        let client = Arc::new(IntervalsClient::new(
            Box::new(NoNetwork),
            ApiCredentials::new("synthetic".to_string(), false),
            "https://test.invalid".to_string(),
            Box::new(|_| Box::pin(std::future::ready(()))),
            Box::new(|_| {}),
            Box::new(TestPlatform),
        ));
        let reads = AthleteReads::new(
            client,
            "owner",
            vec!["owner".to_string(), "runner".to_string()],
            || instant("2027-03-04T05:30:00Z"),
            |at| at.with_timezone(&chrono_tz::America::Chicago).date_naive(),
        );
        AppSession::new(
            reads,
            Arc::new(WriteCoordinator::new()),
            PreferencesServices::new(Arc::new(Preferences)),
            || instant("2027-03-04T05:30:00Z"),
            |at| at.with_timezone(&chrono_tz::America::Chicago).date_naive(),
            policy,
            None,
        )
    }

    fn plan(timezone: Option<&str>) -> runningcoach_data::dtos::TrainingPlanDto {
        runningcoach_data::dtos::TrainingPlanDto {
            athlete_id: None,
            training_plan_id: None,
            training_plan_start_date: None,
            timezone: timezone.map(str::to_string),
            training_plan: None,
        }
    }

    #[test]
    fn athlete_dates_use_i_ana_first_and_then_the_device_for_the_same_instant() {
        let session = session(SessionPolicy::default());
        assert_eq!(
            NaiveDate::from_ymd_opt(2027, 3, 4).unwrap(),
            session.today(&plan(Some("Pacific/Auckland")))
        );
        assert_eq!(
            NaiveDate::from_ymd_opt(2027, 3, 3).unwrap(),
            session.today(&plan(None))
        );
    }

    #[test]
    fn strict_policy_refuses_a_missing_or_invalid_athlete_zone() {
        let session = session(SessionPolicy {
            athlete_zone_required: true,
            ..SessionPolicy::default()
        });
        assert_eq!(
            NaiveDate::from_ymd_opt(2027, 3, 3).unwrap(),
            session
                .verification_today(&plan(Some("America/Chicago")))
                .unwrap()
        );
        for timezone in [None, Some(""), Some("Not/AZone")] {
            assert_eq!(
                Some("Set your time zone in intervals.icu before editing."),
                session
                    .verification_today(&plan(timezone))
                    .err()
                    .map(|error| error.message)
            );
        }
    }

    #[test]
    fn replacing_the_roster_moves_a_removed_selection_back_to_owner() {
        let session = session(SessionPolicy::default());
        session.select("runner").unwrap();
        assert_eq!("runner", session.selected_athlete_id());

        session
            .set_coached(&[
                "other".to_string(),
                "owner".to_string(),
                "other".to_string(),
            ])
            .unwrap();

        assert_eq!(vec!["owner", "other"], session.athlete_ids());
        assert_eq!("owner", session.selected_athlete_id());
        assert_eq!(2, session.selection_epoch());
    }

    #[test]
    fn a_stale_away_and_back_commit_is_rejected() {
        let session = session(SessionPolicy::default());
        let token = session.commit_token();
        session.select("runner").unwrap();
        session.select("owner").unwrap();

        assert!(!session.is_commit_current(&token));
    }

    #[test]
    fn close_refuses_while_a_write_runs_and_drains_after_a_successful_close() {
        let session = session(SessionPolicy::default());
        let permit = session
            .writes()
            .try_acquire("owner")
            .expect("the write permit");
        assert!(!session.close());

        drop(permit);
        assert!(block_on(session.close_and_drain()));
        assert!(session.commit_token().generation() > 0);
    }
}
