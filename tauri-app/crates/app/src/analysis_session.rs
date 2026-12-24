//! Runtime-neutral, read-only inputs for dashboard and suggestion analysis.

use std::collections::BTreeSet;
use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::dtos::{AthleteDto, TrainingPlanDto};
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::wellness::WellnessRecord;
use runningcoach_domain::workout_model::DistanceUnit;
use serde::Serialize;

use crate::app_session::AppSession;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CapturedAnalysisSelection {
    pub owner_id: String,
    pub athlete_id: String,
    pub epoch: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AnalysisSourceError {
    pub message: String,
}

impl std::fmt::Display for AnalysisSourceError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for AnalysisSourceError {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AnalysisPreferencesError {
    pub message: String,
    pub missing: bool,
}

impl std::fmt::Display for AnalysisPreferencesError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for AnalysisPreferencesError {}

/// The narrow read seam consumed by analysis. It intentionally contains no update or patch method.
pub trait AnalysisReadSource: MaybeSend + MaybeSync {
    fn owner_id(&self) -> &str;
    fn selected_athlete_id(&self) -> String;
    fn selection_epoch(&self) -> i64;
    fn distance_unit(&self) -> Option<DistanceUnit>;
    fn analysis_today(&self, plan: &TrainingPlanDto) -> Result<NaiveDate, AnalysisSourceError>;

    fn training_plan<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<TrainingPlanDto, AnalysisSourceError>>;
    fn athlete<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, AnalysisSourceError>>;
    fn activities<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        with_intervals_for: BTreeSet<String>,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>>;
    fn activities_before<'a>(
        &'a self,
        from: NaiveDate,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>>;
    fn wellness<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<WellnessRecord>, AnalysisSourceError>>;
    fn events_with_lookback<'a>(
        &'a self,
        from: NaiveDate,
        to: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>>;
    fn injury_events<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>>;
    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, AnalysisSourceError>>;
    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, AnalysisSourceError>>;
    fn preferences<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, AnalysisPreferencesError>>;
}

/// One immutable owner/athlete/epoch context and the live read source it owns.
///
/// Mutable athlete selection is consulted only to reject a stale request; all reads use the
/// captured owner and athlete IDs.
pub struct AnalysisSession {
    source: Arc<dyn AnalysisReadSource>,
    captured: CapturedAnalysisSelection,
}

impl AnalysisSession {
    pub fn new(source: Arc<dyn AnalysisReadSource>) -> Self {
        let captured = CapturedAnalysisSelection {
            owner_id: source.owner_id().to_string(),
            athlete_id: source.selected_athlete_id(),
            epoch: source.selection_epoch(),
        };
        Self { source, captured }
    }

    pub fn for_session(session: Arc<AppSession>) -> Self {
        Self::new(session)
    }

    pub fn captured(&self) -> &CapturedAnalysisSelection {
        &self.captured
    }

    pub fn source(&self) -> &dyn AnalysisReadSource {
        self.source.as_ref()
    }

    pub fn is_current(&self) -> bool {
        self.source.owner_id() == self.captured.owner_id
            && self.source.selected_athlete_id() == self.captured.athlete_id
            && self.source.selection_epoch() == self.captured.epoch
    }
}

impl AnalysisReadSource for AppSession {
    fn owner_id(&self) -> &str {
        AppSession::owner_id(self)
    }

    fn selected_athlete_id(&self) -> String {
        self.reads.selected_athlete_id()
    }

    fn selection_epoch(&self) -> i64 {
        self.reads.selection_epoch()
    }

    fn distance_unit(&self) -> Option<DistanceUnit> {
        self.distance_unit()
    }

    fn analysis_today(&self, plan: &TrainingPlanDto) -> Result<NaiveDate, AnalysisSourceError> {
        self.verification_today(plan)
            .map_err(|error| AnalysisSourceError {
                message: error.message.to_string(),
            })
    }

    fn training_plan<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<TrainingPlanDto, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .training_plan(athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn athlete<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, AnalysisSourceError>> {
        Box::pin(async move { self.reads.athlete(athlete_id).await.map_err(source_error) })
    }

    fn activities<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        with_intervals_for: BTreeSet<String>,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .activities(oldest, newest, &with_intervals_for, athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn activities_before<'a>(
        &'a self,
        from: NaiveDate,
        today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .activities_before(from, today, athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn wellness<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<WellnessRecord>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .wellness(oldest, newest, athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn events_with_lookback<'a>(
        &'a self,
        from: NaiveDate,
        to: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .events_with_lookback(from, to, athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn injury_events<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .injury_events(oldest, newest, athlete_id)
                .await
                .map_err(source_error)
        })
    }

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, AnalysisSourceError>> {
        Box::pin(async move { self.reads.owner_folders().await.map_err(source_error) })
    }

    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, AnalysisSourceError>> {
        Box::pin(async move {
            self.reads
                .folder_workouts(folder_id)
                .await
                .map_err(source_error)
        })
    }

    fn preferences<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, AnalysisPreferencesError>> {
        Box::pin(async move {
            self.preferences()
                .read(resources)
                .await
                .map_err(|error| AnalysisPreferencesError {
                    message: error.to_string(),
                    missing: error.missing,
                })
        })
    }
}

fn source_error(error: impl std::fmt::Display) -> AnalysisSourceError {
    AnalysisSourceError {
        message: error.to_string(),
    }
}
