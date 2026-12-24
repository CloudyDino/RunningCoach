//! Read, selection and write-gate seams shared by PlanWriter and VerificationRunner.

use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;

use crate::app_session::AppSession;
use crate::preferences_services::PreferencesServices;
use crate::selected_athlete_session::{SelectedAthleteSession, SelectionCommitToken};
use crate::write_coordinator::WriteAccess;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlanWriteScope {
    pub owner_id: String,
    pub athlete_id: String,
    pub selection_epoch: i64,
    pub draft_revision: u64,
}

impl PlanWriteScope {
    pub fn validate(&self, session: &dyn PlanWriteSession) -> Result<(), PlanSessionError> {
        if self.owner_id != session.owner_id()
            || self.athlete_id != session.selected_athlete_id()
            || self.selection_epoch != session.selection_epoch()
        {
            return Err(PlanSessionError::stale(
                "This plan belongs to another athlete selection; review it again.",
            ));
        }
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlanSessionError {
    pub message: String,
    pub stale: bool,
}

impl PlanSessionError {
    pub fn read(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            stale: false,
        }
    }

    pub fn stale(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            stale: true,
        }
    }
}

impl std::fmt::Display for PlanSessionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for PlanSessionError {}

pub trait VerificationSession: MaybeSend + MaybeSync {
    fn owner_id(&self) -> &str;
    fn client(&self) -> &IntervalsClient;
    fn preferences(&self) -> &PreferencesServices;

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, PlanSessionError>>;
    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, PlanSessionError>>;
    fn training_plan<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<runningcoach_data::dtos::TrainingPlanDto, PlanSessionError>>;
    fn verification_today(
        &self,
        plan: &runningcoach_data::dtos::TrainingPlanDto,
    ) -> Result<NaiveDate, PlanSessionError>;
    fn athlete_today(&self, plan: &runningcoach_data::dtos::TrainingPlanDto) -> Option<NaiveDate>;
    fn future_events<'a>(
        &'a self,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, PlanSessionError>>;
}

pub trait PlanWriteSession: VerificationSession {
    fn selected_athlete_id(&self) -> String;
    fn selection_epoch(&self) -> i64;
    fn selection_commit_token(&self) -> SelectionCommitToken;
    fn is_selection_current(&self, token: &SelectionCommitToken) -> bool;
    fn writes(&self) -> &dyn WriteAccess;

    fn first_changeable_day<'a>(
        &'a self,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<NaiveDate, PlanSessionError>>;

    fn athlete_preferences(
        &self,
        athlete_id: &str,
    ) -> BoxFuture<'_, Result<AppPreferences, PlanSessionError>> {
        let resources = ResourceSet::new([
            runningcoach_data::preferences_access::PreferenceResources::athlete(athlete_id),
        ]);
        Box::pin(async move {
            self.preferences()
                .read(&resources)
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))
        })
    }
}

impl VerificationSession for AppSession {
    fn owner_id(&self) -> &str {
        AppSession::owner_id(self)
    }

    fn client(&self) -> &IntervalsClient {
        self.reads.client()
    }

    fn preferences(&self) -> &PreferencesServices {
        AppSession::preferences(self)
    }

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, PlanSessionError>> {
        Box::pin(async move {
            self.reads
                .owner_folders()
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))
        })
    }

    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, PlanSessionError>> {
        Box::pin(async move {
            self.reads
                .folder_workouts(folder_id)
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))
        })
    }

    fn training_plan<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<runningcoach_data::dtos::TrainingPlanDto, PlanSessionError>> {
        Box::pin(async move {
            AppSession::training_plan(self, Some(athlete_id))
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))
        })
    }

    fn verification_today(
        &self,
        plan: &runningcoach_data::dtos::TrainingPlanDto,
    ) -> Result<NaiveDate, PlanSessionError> {
        AppSession::verification_today(self, plan)
            .map_err(|error| PlanSessionError::read(error.message))
    }

    fn athlete_today(&self, plan: &runningcoach_data::dtos::TrainingPlanDto) -> Option<NaiveDate> {
        AppSession::athlete_today(self, plan)
    }

    fn future_events<'a>(
        &'a self,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, PlanSessionError>> {
        Box::pin(async move {
            let last = today
                .checked_add_days(chrono::Days::new(
                    crate::preference_read_resources::ANALYSIS_EVENTS_AHEAD_DAYS as u64,
                ))
                .unwrap_or(NaiveDate::MAX);
            self.reads
                .events_with_lookback(today, last, athlete_id)
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))
        })
    }
}

impl PlanWriteSession for AppSession {
    fn selected_athlete_id(&self) -> String {
        SelectedAthleteSession::selected_athlete_id(self)
    }

    fn selection_epoch(&self) -> i64 {
        SelectedAthleteSession::selection_epoch(self)
    }

    fn selection_commit_token(&self) -> SelectionCommitToken {
        SelectedAthleteSession::selection_commit_token(self)
    }

    fn is_selection_current(&self, token: &SelectionCommitToken) -> bool {
        SelectedAthleteSession::is_selection_current(self, token)
    }

    fn writes(&self) -> &dyn WriteAccess {
        SelectedAthleteSession::writes(self)
    }

    fn first_changeable_day<'a>(
        &'a self,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<NaiveDate, PlanSessionError>> {
        Box::pin(async move {
            let activities = self
                .reads
                .activities(today, today, &Default::default(), athlete_id)
                .await
                .map_err(|error| PlanSessionError::read(error.to_string()))?;
            Ok(runningcoach_domain::plan_revision::first_changeable_day(
                today,
                &activities,
            ))
        })
    }
}

pub type SharedPlanWriteSession = Arc<dyn PlanWriteSession>;
