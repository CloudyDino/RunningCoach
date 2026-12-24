//! The narrow read session consumed by Calendar. Production delegates to F3; tests use a
//! deterministic port without creating a second account or client layer.

use std::collections::{BTreeSet, HashMap, HashSet};
use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::dtos::TrainingPlanDto;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;

use crate::app_session::AppSession;
use crate::athlete_reads::AthleteReadError;
use crate::connected_session::{ConnectedSession, SessionCommitToken};
use crate::preferences_services::PreferencesException;
use crate::selected_athlete_session::SelectedAthleteSession;

#[derive(Debug)]
pub enum CalendarSessionError {
    Read(AthleteReadError),
    Preferences { missing: bool },
    Closed,
}

impl From<AthleteReadError> for CalendarSessionError {
    fn from(error: AthleteReadError) -> Self {
        Self::Read(error)
    }
}

impl From<PreferencesException> for CalendarSessionError {
    fn from(error: PreferencesException) -> Self {
        Self::Preferences {
            missing: error.missing,
        }
    }
}

impl std::fmt::Display for CalendarSessionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Read(error) => error.fmt(f),
            Self::Preferences { .. } => f.write_str("Calendar preferences are unavailable."),
            Self::Closed => f.write_str("The session was closed."),
        }
    }
}

impl std::error::Error for CalendarSessionError {}

/// All Calendar network/store I/O. Each athlete-scoped request names its athlete explicitly.
pub trait CalendarSession: MaybeSend + MaybeSync {
    fn owner_id(&self) -> String;
    fn athlete_id(&self) -> String;
    fn athlete_ids(&self) -> Vec<String>;
    fn selection_epoch(&self) -> i64;
    fn commit_token(&self) -> SessionCommitToken;
    fn is_commit_current(&self, token: &SessionCommitToken) -> bool;
    fn today(&self, plan: &TrainingPlanDto) -> NaiveDate;

    fn training_plan(
        &self,
        athlete_id: String,
    ) -> BoxFuture<'_, Result<TrainingPlanDto, CalendarSessionError>>;
    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CalendarSessionError>>;
    fn preferences(
        &self,
        resources: ResourceSet,
    ) -> BoxFuture<'_, Result<AppPreferences, CalendarSessionError>>;
    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, CalendarSessionError>>;
    fn events(
        &self,
        athlete_id: String,
        oldest: NaiveDate,
        newest: NaiveDate,
    ) -> BoxFuture<'_, Result<Vec<CalendarEvent>, CalendarSessionError>>;
    fn activities(
        &self,
        athlete_id: String,
        oldest: NaiveDate,
        newest: NaiveDate,
    ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>>;
    fn with_intervals(
        &self,
        athlete_id: String,
        activities: Vec<RunActivity>,
        ids: BTreeSet<String>,
    ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>>;
}

/// The F3 production adapter. It is the only production Calendar path.
pub struct AppCalendarSession {
    session: Arc<AppSession>,
}

impl AppCalendarSession {
    pub fn new(session: Arc<AppSession>) -> Self {
        Self { session }
    }
}

impl CalendarSession for AppCalendarSession {
    fn owner_id(&self) -> String {
        self.session.owner_id().to_string()
    }

    fn athlete_id(&self) -> String {
        self.session.selected_athlete_id()
    }

    fn athlete_ids(&self) -> Vec<String> {
        self.session.athlete_ids()
    }

    fn selection_epoch(&self) -> i64 {
        self.session.selection_epoch()
    }

    fn commit_token(&self) -> SessionCommitToken {
        self.session.commit_token()
    }

    fn is_commit_current(&self, token: &SessionCommitToken) -> bool {
        self.session.is_commit_current(token)
    }

    fn today(&self, plan: &TrainingPlanDto) -> NaiveDate {
        self.session.today(plan)
    }

    fn training_plan(
        &self,
        athlete_id: String,
    ) -> BoxFuture<'_, Result<TrainingPlanDto, CalendarSessionError>> {
        Box::pin(async move { Ok(self.session.reads.training_plan(&athlete_id).await?) })
    }

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CalendarSessionError>> {
        Box::pin(async move { Ok(self.session.reads.owner_folders().await?) })
    }

    fn preferences(
        &self,
        resources: ResourceSet,
    ) -> BoxFuture<'_, Result<AppPreferences, CalendarSessionError>> {
        Box::pin(async move { Ok(self.session.preferences().read(&resources).await?) })
    }

    fn folder_workouts(
        &self,
        folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, CalendarSessionError>> {
        Box::pin(async move { Ok(self.session.reads.folder_workouts(folder_id).await?) })
    }

    fn events(
        &self,
        athlete_id: String,
        oldest: NaiveDate,
        newest: NaiveDate,
    ) -> BoxFuture<'_, Result<Vec<CalendarEvent>, CalendarSessionError>> {
        Box::pin(async move {
            Ok(self
                .session
                .reads
                .events(oldest, newest, &athlete_id)
                .await?)
        })
    }

    fn activities(
        &self,
        athlete_id: String,
        oldest: NaiveDate,
        newest: NaiveDate,
    ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>> {
        Box::pin(async move {
            Ok(self
                .session
                .reads
                .activities(oldest, newest, &BTreeSet::new(), &athlete_id)
                .await?)
        })
    }

    fn with_intervals(
        &self,
        athlete_id: String,
        activities: Vec<RunActivity>,
        ids: BTreeSet<String>,
    ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>> {
        Box::pin(async move {
            Ok(self
                .session
                .reads
                .with_intervals(activities, &ids, &athlete_id)
                .await?)
        })
    }
}

/// The 03-owned validated records this holder is allowed to consume. Production remains
/// unavailable until that codec/read service is registered; local events still render.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarPlanReadScope {
    pub owner_id: String,
    pub athlete_id: String,
    pub connected_athlete_ids: Vec<String>,
    pub folders: Vec<FolderSnapshot>,
    pub event_ids: HashSet<i64>,
    pub selected_folder_id: Option<i64>,
    pub applied_folder_id: Option<i64>,
    pub preferences: AppPreferences,
}

#[derive(Debug, Clone, PartialEq)]
pub struct CalendarPlanContext {
    pub methods: HashMap<i64, String>,
    pub method: Option<String>,
    pub walks_counted: bool,
    pub moved: HashMap<i64, i64>,
    pub applied_moved: HashSet<i64>,
    pub deleted_workouts: HashSet<i64>,
    pub prior_plan_names: HashMap<i64, String>,
    pub prior_plan_cutoff: Option<NaiveDate>,
    pub settings_known: bool,
}

impl Default for CalendarPlanContext {
    fn default() -> Self {
        Self {
            methods: HashMap::new(),
            method: None,
            walks_counted: true,
            moved: HashMap::new(),
            applied_moved: HashSet::new(),
            deleted_workouts: HashSet::new(),
            prior_plan_names: HashMap::new(),
            prior_plan_cutoff: None,
            settings_known: false,
        }
    }
}

pub trait CalendarPlanReads: MaybeSend + MaybeSync {
    fn read(&self, scope: CalendarPlanReadScope) -> CalendarPlanContext;
}

#[derive(Debug, Default)]
pub struct UnavailableCalendarPlanReads;

impl CalendarPlanReads for UnavailableCalendarPlanReads {
    fn read(&self, _scope: CalendarPlanReadScope) -> CalendarPlanContext {
        CalendarPlanContext::default()
    }
}
