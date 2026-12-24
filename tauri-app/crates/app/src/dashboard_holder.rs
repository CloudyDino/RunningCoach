//! Dashboard read inputs, projection and live read-only publication.

use std::collections::BTreeSet;
use std::sync::{Arc, Mutex, MutexGuard, Weak};

use chrono::{DateTime, Duration, NaiveDate, Utc};
use runningcoach_data::dtos::TrainingPlanDto;
use runningcoach_data::maybe_send::SharedFn;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::PreferenceResources;
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::calendar_span::EventSpans;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::wellness::wellness_series;
use runningcoach_domain::wellness::WellnessRecord;
use runningcoach_domain::workout_model::VolumeUnit;

use crate::analysed_folder::AnalyseScope;
use crate::analysis_service::AnalysisContext;
use crate::analysis_session::AnalysisSession;
use crate::app_session::{AppSession, DASHBOARD_WEEKS};
use crate::athlete_reads::{AthleteReadError, AthleteReads};
use crate::calendar_month::{self, EntryContext};
use crate::connected_session::{ConnectedSession, OwnerProfile};
use crate::moved_events;
use crate::plan_record_analysis;
use crate::preference_read_resources::preference_read_resources;
use crate::selected_athlete_session::SelectionCommitToken;
use crate::shared_plan_read::{self, SharedPlanRead, SharedPlanReadScope};
use crate::suggestions_summary::{
    CompletedSuggestions, SuggestionsSummaryPublisher, SuggestionsSummaryScope,
};

#[path = "dashboard_fitness.rs"]
pub mod dashboard_fitness;
#[path = "dashboard_readiness.rs"]
pub mod dashboard_readiness;
#[path = "dashboard_state.rs"]
pub mod dashboard_state;
#[path = "effective_form.rs"]
pub mod effective_form;
#[path = "season.rs"]
pub mod season;

use dashboard_state::{dashboard_analysis, DashboardStateV1};
use dashboard_state::{filtered_recent_runs, DashboardState, PlanContext};
use effective_form::{EffectiveForm, EffectiveFormRead};

pub const FITNESS_WEEKS_AHEAD: u8 = 2;
pub const PLANNED_WEEKS_AHEAD: u8 = 4;
pub const UPCOMING_DAYS: u8 = 7;

pub type DashboardListener = Arc<SharedFn<(), ()>>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DashboardScopeSnapshot {
    pub generation: u64,
    pub connection_generation: u64,
    pub selection_epoch: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DashboardRefreshError {
    Read(String),
    Preferences(String),
    Stale,
}

impl std::fmt::Display for DashboardRefreshError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Read(message) | Self::Preferences(message) => f.write_str(message),
            Self::Stale => f.write_str("The Dashboard load became stale."),
        }
    }
}

impl std::error::Error for DashboardRefreshError {}

#[derive(Default)]
struct DashboardHolderState {
    generation: u64,
    connection_generation: Option<u64>,
    selection_epoch: Option<i64>,
    snapshot: Option<DashboardStateV1>,
    listeners: Vec<DashboardListener>,
}

/// Runtime-neutral live Dashboard owner. The runtime only invokes `refresh` and subscribes to
/// its snapshots; all network, preference and analysis reads remain here.
pub struct DashboardHolder {
    session: Arc<AppSession>,
    publisher: Arc<SuggestionsSummaryPublisher>,
    form: Mutex<EffectiveForm>,
    state: Mutex<DashboardHolderState>,
}

impl DashboardHolder {
    #[cfg_attr(target_arch = "wasm32", allow(clippy::arc_with_non_send_sync))]
    pub fn from_session(session: Arc<AppSession>) -> Arc<Self> {
        Self::with_summary_publisher(session, Arc::new(SuggestionsSummaryPublisher::new()))
    }

    #[cfg_attr(target_arch = "wasm32", allow(clippy::arc_with_non_send_sync))]
    pub fn with_summary_publisher(
        session: Arc<AppSession>,
        publisher: Arc<SuggestionsSummaryPublisher>,
    ) -> Arc<Self> {
        let holder = Arc::new(Self {
            session,
            publisher: Arc::clone(&publisher),
            form: Mutex::new(EffectiveForm::default()),
            state: Mutex::new(DashboardHolderState::default()),
        });
        let weak: Weak<Self> = Arc::downgrade(&holder);
        publisher.subscribe(move || {
            if let Some(holder) = weak.upgrade() {
                holder.sync_analysis();
            }
        });
        holder
    }

    pub fn summary_publisher(&self) -> Arc<SuggestionsSummaryPublisher> {
        Arc::clone(&self.publisher)
    }

    pub fn snapshot(&self) -> Option<DashboardStateV1> {
        lock(&self.state).snapshot.clone()
    }

    pub fn generation(&self) -> u64 {
        lock(&self.state).generation
    }

    pub fn selection_epoch(&self) -> Option<i64> {
        lock(&self.state).selection_epoch
    }

    pub fn connection_generation(&self) -> Option<u64> {
        lock(&self.state).connection_generation
    }

    pub fn scope_snapshot(&self) -> DashboardScopeSnapshot {
        let state = lock(&self.state);
        DashboardScopeSnapshot {
            generation: state.generation,
            connection_generation: state.connection_generation.unwrap_or(0),
            selection_epoch: state.selection_epoch,
        }
    }

    /// Installs a listener and immediately replays the current snapshot.
    pub fn set_listener<F>(&self, listener: F)
    where
        F: Fn()
            + runningcoach_data::maybe_send::MaybeSend
            + runningcoach_data::maybe_send::MaybeSync
            + 'static,
    {
        let listener: DashboardListener = Arc::new(move |()| listener());
        let mut state = lock(&self.state);
        state.listeners.clear();
        state.listeners.push(Arc::clone(&listener));
        drop(state);
        listener(());
    }

    pub async fn refresh(&self) -> Result<DashboardStateV1, DashboardRefreshError> {
        let scope = DashboardReadScope::capture(&self.session.reads);
        let commit = self.session.commit_token();
        let connection_generation = commit.generation();
        let generation = self.begin_load(&scope, connection_generation);

        let core = match read_dashboard_inputs(&self.session.reads, scope.clone()).await {
            Ok(core) => core,
            Err(DashboardReadError::StaleSelection) => return Err(DashboardRefreshError::Stale),
            Err(_) => {
                self.commit_read_failure(
                    &commit,
                    generation,
                    &scope.athlete_id,
                    "The Dashboard source could not be read.",
                )?;
                return Err(DashboardRefreshError::Read(
                    "The Dashboard source could not be read.".to_string(),
                ));
            }
        };
        let plan_result =
            read_dashboard_plan_inputs(&self.session.reads, scope.clone(), &core.plan, core.today)
                .await;
        let (plan, plan_error) = match plan_result {
            Ok(plan) => (Some(plan), None),
            Err(_) => (
                None,
                Some("Dashboard preferences could not be read.".to_string()),
            ),
        };

        let mut resources = preference_read_resources(
            &scope.athlete_id,
            Some(&scope.owner_id),
            core.plan.training_plan_id,
        )
        .iter()
        .cloned()
        .collect::<Vec<_>>();
        resources.push(PreferenceResources::DISPLAY);
        let (preferences, preference_error) = match self
            .session
            .preferences()
            .read(&ResourceSet::new(resources))
            .await
        {
            Ok(preferences) => (Some(preferences), None),
            Err(error) => (None, Some(error.to_string())),
        };
        let owner = self.session.owner_profile().await;
        if !self.session.is_commit_current(&commit) || !self.is_generation_current(generation) {
            return Err(DashboardRefreshError::Stale);
        }

        let projected = {
            let mut form = lock(&self.form);
            refresh_dashboard(ReadContext {
                core: &core,
                plan: plan.as_ref(),
                preferences: preferences.as_ref(),
                owner_profile: &owner,
                connection_generation,
                form: &mut form,
                loaded_at: Some(self.session.now()),
                plan_error: plan_error.or(preference_error),
            })
        };
        let summary_scope = SuggestionsSummaryScope::new(
            connection_generation,
            scope.athlete_id.clone(),
            scope.selection_epoch,
        );
        let analysis_token = self.publisher.begin_load(summary_scope.clone());
        let mut dto = DashboardStateV1::from(&projected);
        dto.analysis = Some(dashboard_analysis(
            &self.publisher.snapshot(),
            &scope.athlete_id,
        ));
        self.commit_dashboard(&commit, generation, dto)?;

        let source: Arc<dyn crate::analysis_session::AnalysisReadSource> = self.session.clone();
        let analysis = AnalysisSession::new(source);
        let completed = analysis
            .analyse_read(AnalyseScope::applied())
            .await
            .map(completed_suggestions)
            .map_err(|error| error.to_string());
        if !self.session.is_commit_current(&commit) || !self.is_generation_current(generation) {
            return Err(DashboardRefreshError::Stale);
        }
        let _ = self
            .publisher
            .complete_load(summary_scope, analysis_token, completed);
        self.refresh_analysis_for_current_snapshot(generation);
        self.snapshot().ok_or_else(|| {
            DashboardRefreshError::Read("Dashboard snapshot unavailable.".to_string())
        })
    }

    fn begin_load(&self, scope: &DashboardReadScope, connection_generation: u64) -> u64 {
        let (generation, changed, listeners) = {
            let mut state = lock(&self.state);
            state.generation = state.generation.wrapping_add(1);
            state.connection_generation = Some(connection_generation);
            state.selection_epoch = Some(scope.selection_epoch);
            let generation = state.generation;
            let same_athlete = state
                .snapshot
                .as_ref()
                .is_some_and(|snapshot| snapshot.athlete_id == scope.athlete_id);
            if !same_athlete {
                state.snapshot = None;
            }
            let loading = state.snapshot.as_mut().map(|snapshot| {
                snapshot.loading = true;
                snapshot.error = None;
                snapshot.clone()
            });
            (
                generation,
                !same_athlete || loading.is_some(),
                state.listeners.clone(),
            )
        };
        if changed {
            notify(&listeners);
        }
        generation
    }

    fn is_generation_current(&self, generation: u64) -> bool {
        lock(&self.state).generation == generation
    }

    fn commit_dashboard(
        &self,
        commit: &crate::connected_session::SessionCommitToken,
        generation: u64,
        snapshot: DashboardStateV1,
    ) -> Result<(), DashboardRefreshError> {
        if !self.session.is_commit_current(commit) || !self.is_generation_current(generation) {
            return Err(DashboardRefreshError::Stale);
        }
        let listeners = {
            let mut state = lock(&self.state);
            if state.generation != generation {
                return Err(DashboardRefreshError::Stale);
            }
            state.snapshot = Some(snapshot);
            state.listeners.clone()
        };
        notify(&listeners);
        Ok(())
    }

    fn commit_read_failure(
        &self,
        commit: &crate::connected_session::SessionCommitToken,
        generation: u64,
        athlete_id: &str,
        message: &str,
    ) -> Result<(), DashboardRefreshError> {
        if !self.session.is_commit_current(commit) || !self.is_generation_current(generation) {
            return Err(DashboardRefreshError::Stale);
        }
        let listeners = {
            let mut state = lock(&self.state);
            if state.generation != generation {
                return Err(DashboardRefreshError::Stale);
            }
            match state.snapshot.as_mut() {
                Some(snapshot) => {
                    snapshot.loading = false;
                    snapshot.error = Some(message.to_string());
                    snapshot.loaded_at = None;
                }
                None => {
                    state.snapshot = Some(DashboardStateV1::failed(
                        athlete_id.to_string(),
                        message.to_string(),
                    ));
                }
            }
            state.listeners.clone()
        };
        notify(&listeners);
        Ok(())
    }

    fn sync_analysis(&self) {
        let generation = self.generation();
        self.refresh_analysis_for_current_snapshot(generation);
    }

    fn refresh_analysis_for_current_snapshot(&self, generation: u64) {
        let listeners = {
            let mut state = lock(&self.state);
            if state.generation != generation {
                return;
            }
            let Some(snapshot) = state.snapshot.as_mut() else {
                return;
            };
            snapshot.analysis = Some(dashboard_analysis(
                &self.publisher.snapshot(),
                &snapshot.athlete_id,
            ));
            state.listeners.clone()
        };
        notify(&listeners);
    }
}

impl EffectiveFormRead for DashboardHolder {
    fn as_percent(&self) -> bool {
        self.snapshot()
            .is_some_and(|snapshot| snapshot.effective_form.form_as_percent)
    }
}

fn completed_suggestions(context: AnalysisContext) -> CompletedSuggestions {
    let suggestions = context
        .suggestions
        .into_iter()
        .map(|suggestion| suggestion.value)
        .collect::<Vec<_>>();
    CompletedSuggestions {
        suggestions,
        folder_id: context.folder_id,
        calendar_upcoming: context
            .calendar
            .as_ref()
            .map(|calendar| calendar.upcoming as usize),
        calendar_unreadable: context
            .calendar
            .as_ref()
            .map(|calendar| calendar.unreadable_event_ids.len())
            .unwrap_or(0),
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn notify(listeners: &[DashboardListener]) {
    for listener in listeners {
        listener(());
    }
}

/// The already-read, pure inputs for one staged Dashboard publication.
///
/// Network and preference I/O remains in the existing read functions. `plan` is absent only
/// when that second stage failed, so the first-stage history and wellness remain publishable.
#[derive(Debug)]
pub struct ReadContext<'a> {
    pub core: &'a DashboardReadInputs,
    pub plan: Option<&'a DashboardPlanReadInputs>,
    pub preferences: Option<&'a AppPreferences>,
    pub owner_profile: &'a OwnerProfile,
    pub connection_generation: u64,
    pub form: &'a mut EffectiveForm,
    pub loaded_at: Option<DateTime<Utc>>,
    pub plan_error: Option<String>,
}

/// An inclusive upstream read range, in the athlete's local calendar.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DashboardReadRange {
    pub oldest: NaiveDate,
    pub newest: NaiveDate,
}

/// Immutable owner and athlete identity captured before any Dashboard request starts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DashboardReadScope {
    pub owner_id: String,
    pub athlete_id: String,
    pub selection_epoch: i64,
}

impl DashboardReadScope {
    pub fn capture(reads: &AthleteReads) -> Self {
        let selection = selection_token(reads);
        Self {
            owner_id: reads.owner_id.clone(),
            athlete_id: selection.athlete_id,
            selection_epoch: selection.epoch,
        }
    }

    pub fn selection_token(&self) -> SelectionCommitToken {
        SelectionCommitToken {
            athlete_id: self.athlete_id.clone(),
            epoch: self.selection_epoch,
        }
    }

    fn is_current(&self, reads: &AthleteReads) -> bool {
        self.owner_id == reads.owner_id && self.selection_token() == selection_token(reads)
    }
}

#[derive(Debug)]
pub enum DashboardReadError {
    Read(AthleteReadError),
    StaleSelection,
}

impl std::fmt::Display for DashboardReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Read(error) => error.fmt(f),
            Self::StaleSelection => {
                f.write_str("The selected athlete changed before the Dashboard read completed.")
            }
        }
    }
}

impl std::error::Error for DashboardReadError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Read(error) => Some(error),
            Self::StaleSelection => None,
        }
    }
}

impl From<AthleteReadError> for DashboardReadError {
    fn from(error: AthleteReadError) -> Self {
        Self::Read(error)
    }
}

/// The three fatal, staged reads at the start of `DashboardHolder.refresh`.
#[derive(Debug)]
pub struct DashboardReadInputs {
    pub scope: DashboardReadScope,
    pub plan: TrainingPlanDto,
    pub today: NaiveDate,
    pub activity_range: DashboardReadRange,
    pub wellness_range: DashboardReadRange,
    pub activities: Vec<RunActivity>,
    pub wellness: Vec<WellnessRecord>,
}

/// Plan-context reads. A failed owner-folder read is retained for the holder's matching-local
/// fallback; a failed workout or event read makes this phase unavailable.
#[derive(Debug)]
pub struct DashboardPlanReadInputs {
    pub scope: DashboardReadScope,
    pub plan_id: Option<i64>,
    pub event_range: DashboardReadRange,
    pub events: Vec<CalendarEvent>,
    pub owner_folders: Option<Result<Vec<FolderSnapshot>, AthleteReadError>>,
    pub workouts: Vec<PlanWorkout>,
}

/// Read the training plan, 12-week activity history and 12-week/two-week-ahead wellness window.
///
/// Every athlete-scoped request uses the immutable athlete captured in `scope`. The mutable
/// selection is consulted only to reject a stale result before it is returned.
pub async fn read_dashboard_inputs(
    reads: &AthleteReads,
    scope: DashboardReadScope,
) -> Result<DashboardReadInputs, DashboardReadError> {
    ensure_current(reads, &scope)?;
    let plan = reads.training_plan(&scope.athlete_id).await?;
    let today = reads.today(&plan);
    let activity_range = DashboardReadRange {
        oldest: today - Duration::weeks(i64::from(DASHBOARD_WEEKS)),
        newest: today,
    };
    let wellness_range = DashboardReadRange {
        oldest: activity_range.oldest,
        newest: today + Duration::weeks(i64::from(FITNESS_WEEKS_AHEAD)),
    };
    let activities = reads
        .activities(
            activity_range.oldest,
            activity_range.newest,
            &BTreeSet::new(),
            &scope.athlete_id,
        )
        .await?;
    let wellness = reads
        .wellness(
            wellness_range.oldest,
            wellness_range.newest,
            &scope.athlete_id,
        )
        .await?;
    ensure_current(reads, &scope)?;

    Ok(DashboardReadInputs {
        scope,
        plan,
        today,
        activity_range,
        wellness_range,
        activities,
        wellness,
    })
}

/// Read the Dashboard's applied-plan calendar, owner folders and owner-library workouts.
///
/// The event range matches `DashboardHolder`: this week through the four following weeks, with
/// `AthleteReads::events_with_lookback` widening the request for long-running calendar spans.
pub async fn read_dashboard_plan_inputs(
    reads: &AthleteReads,
    scope: DashboardReadScope,
    plan: &TrainingPlanDto,
    today: NaiveDate,
) -> Result<DashboardPlanReadInputs, DashboardReadError> {
    ensure_current(reads, &scope)?;
    let monday = monday_on_or_before(today);
    let event_range = DashboardReadRange {
        oldest: monday,
        newest: monday + Duration::weeks(i64::from(PLANNED_WEEKS_AHEAD + 1)) - Duration::days(1),
    };
    let plan_id = plan.training_plan_id;
    let owner_folders = match plan_id {
        Some(_) => Some(reads.owner_folders().await),
        None => None,
    };
    let workouts = match plan_id {
        Some(folder_id) => reads.folder_workouts(folder_id).await?,
        None => Vec::new(),
    };
    let events = reads
        .events_with_lookback(event_range.oldest, event_range.newest, &scope.athlete_id)
        .await?;
    ensure_current(reads, &scope)?;

    Ok(DashboardPlanReadInputs {
        scope,
        plan_id,
        event_range,
        events,
        owner_folders,
        workouts,
    })
}

fn selection_token(reads: &AthleteReads) -> SelectionCommitToken {
    SelectionCommitToken {
        athlete_id: reads.selected_athlete_id(),
        epoch: reads.selection_epoch(),
    }
}

fn ensure_current(
    reads: &AthleteReads,
    scope: &DashboardReadScope,
) -> Result<(), DashboardReadError> {
    scope
        .is_current(reads)
        .then_some(())
        .ok_or(DashboardReadError::StaleSelection)
}

#[cfg(test)]
#[allow(clippy::items_after_test_module)]
mod projection_tests {
    use std::collections::HashMap;

    use chrono::TimeZone;
    use runningcoach_data::dtos::{FolderDto, TrainingPlanDto};
    use runningcoach_domain::run_activity::RunActivity;
    use runningcoach_domain::wellness::WellnessRecord;
    use runningcoach_domain::workout_model::{
        LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, WorkoutDoc,
    };

    use super::dashboard_state::{DashboardEntryV1, DashboardStateV1};
    use super::*;
    use crate::calendar_month::DayEntry;

    fn today() -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, 3).unwrap()
    }

    fn core(plan_id: Option<i64>) -> DashboardReadInputs {
        let plan = TrainingPlanDto {
            athlete_id: Some("athlete".to_string()),
            training_plan_id: plan_id,
            training_plan_start_date: plan_id.map(|_| "2027-02-01".to_string()),
            timezone: Some("UTC".to_string()),
            training_plan: plan_id.map(|id| FolderDto {
                id,
                name: "Race plan".to_string(),
                r#type: None,
                start_date_local: Some("2027-02-01".to_string()),
                athlete_id: Some("owner".to_string()),
                description: None,
                starting_ctl: None,
                starting_atl: None,
            }),
        };
        let oldest = today() - Duration::weeks(i64::from(DASHBOARD_WEEKS));
        DashboardReadInputs {
            scope: DashboardReadScope {
                owner_id: "owner".to_string(),
                athlete_id: "athlete".to_string(),
                selection_epoch: 3,
            },
            plan,
            today: today(),
            activity_range: DashboardReadRange {
                oldest,
                newest: today(),
            },
            wellness_range: DashboardReadRange {
                oldest,
                newest: today() + Duration::weeks(2),
            },
            activities: vec![RunActivity {
                id: "run".to_string(),
                start_date_local: today().and_hms_opt(6, 0, 0).unwrap(),
                r#type: Some("Run".to_string()),
                distance_m: Some(5_000.0),
                moving_time_sec: Some(1_500),
                elapsed_time_sec: Some(1_620),
                race: false,
                paired_event_id: None,
                intervals: Vec::new(),
                name: Some("Easy".to_string()),
                average_heartrate: Some(140.0),
                icu_training_load: None,
            }],
            wellness: vec![
                WellnessRecord {
                    date: today(),
                    values: HashMap::from([("ctl".to_string(), 45.4), ("atl".to_string(), 52.6)]),
                },
                WellnessRecord {
                    date: today() + Duration::days(1),
                    values: HashMap::from([("ctl".to_string(), 44.8), ("atl".to_string(), 47.0)]),
                },
            ],
        }
    }

    fn owner() -> OwnerProfile {
        OwnerProfile {
            form_as_percent: crate::connected_session::ReadStatus::Value(false),
        }
    }

    #[test]
    fn staged_plan_failure_keeps_history_fitness_and_drops_loaded_timestamp() {
        let core = core(Some(12));
        let preferences = AppPreferences::default();
        let mut form = EffectiveForm::default();
        let loaded_at = Utc.with_ymd_and_hms(2027, 3, 3, 12, 0, 0).single().unwrap();
        let state = refresh_dashboard(ReadContext {
            core: &core,
            plan: None,
            preferences: Some(&preferences),
            owner_profile: &owner(),
            connection_generation: 1,
            form: &mut form,
            loaded_at: Some(loaded_at),
            plan_error: Some("calendar unavailable".to_string()),
        });

        assert!(state.plan_unavailable);
        assert!(state.loaded_at.is_none());
        assert_eq!(state.recent.len(), 1);
        assert!(state
            .fitness
            .as_ref()
            .is_some_and(|view| view.current().is_some()));
        assert_eq!(state.weeks.len(), 13);
    }

    #[test]
    fn no_plan_is_distinct_from_an_applied_plan_with_no_workouts() {
        let core = core(None);
        let plan = DashboardPlanReadInputs {
            scope: core.scope.clone(),
            plan_id: None,
            event_range: DashboardReadRange {
                oldest: monday_on_or_before(today()),
                newest: monday_on_or_before(today()) + Duration::weeks(5) - Duration::days(1),
            },
            events: Vec::new(),
            owner_folders: None,
            workouts: Vec::new(),
        };
        let preferences = AppPreferences::default();
        let mut form = EffectiveForm::default();
        let state = refresh_dashboard(ReadContext {
            core: &core,
            plan: Some(&plan),
            preferences: Some(&preferences),
            owner_profile: &owner(),
            connection_generation: 1,
            form: &mut form,
            loaded_at: None,
            plan_error: None,
        });

        assert!(state.no_plan_applied);
        assert!(!state.plan_unavailable);
        assert!(state.plan.as_ref().unwrap().planned_weeks.is_empty());
    }

    #[test]
    fn an_applied_empty_plan_is_not_reported_as_no_plan() {
        let core = core(Some(12));
        let folder = FolderSnapshot {
            id: 12,
            name: "Race plan".to_string(),
            start_date: Some(NaiveDate::from_ymd_opt(2027, 2, 1).unwrap()),
            description: None,
            athlete_id: Some("owner".to_string()),
            starting_ctl: None,
            starting_atl: None,
        };
        let plan = DashboardPlanReadInputs {
            scope: core.scope.clone(),
            plan_id: Some(12),
            event_range: DashboardReadRange {
                oldest: monday_on_or_before(today()),
                newest: monday_on_or_before(today()) + Duration::weeks(5) - Duration::days(1),
            },
            events: Vec::new(),
            owner_folders: Some(Ok(vec![folder])),
            workouts: Vec::new(),
        };
        let preferences = AppPreferences::default();
        let mut form = EffectiveForm::default();
        let state = refresh_dashboard(ReadContext {
            core: &core,
            plan: Some(&plan),
            preferences: Some(&preferences),
            owner_profile: &owner(),
            connection_generation: 1,
            form: &mut form,
            loaded_at: None,
            plan_error: None,
        });

        assert!(!state.no_plan_applied);
        assert!(!state.plan_unavailable);
        assert!(state.plan.is_some());
        assert!(state.plan.unwrap().season.is_none());
    }

    #[test]
    fn every_planned_workout_on_a_day_reaches_upcoming() {
        let core = core(Some(12));
        let folder = FolderSnapshot {
            id: 12,
            name: "Race plan".to_string(),
            start_date: Some(NaiveDate::from_ymd_opt(2027, 3, 1).unwrap()),
            description: None,
            athlete_id: Some("owner".to_string()),
            starting_ctl: None,
            starting_atl: None,
        };
        let workouts = (20..=21)
            .map(|id| PlanWorkout {
                id,
                folder_id: 12,
                day: 2,
                name: format!("Workout {id}"),
                description: None,
                doc: None,
            })
            .collect::<Vec<_>>();
        let events = (20..=21)
            .map(|id| {
                CalendarEvent::new(
                    id + 100,
                    CalendarEvent::WORKOUT,
                    today(),
                    &format!("Workout {id}"),
                    Some(12),
                    Some(id),
                )
            })
            .collect();
        let plan = DashboardPlanReadInputs {
            scope: core.scope.clone(),
            plan_id: Some(12),
            event_range: DashboardReadRange {
                oldest: monday_on_or_before(today()),
                newest: monday_on_or_before(today()) + Duration::weeks(5) - Duration::days(1),
            },
            events,
            owner_folders: Some(Ok(vec![folder])),
            workouts,
        };
        let preferences = AppPreferences::default();
        let mut form = EffectiveForm::default();
        let state = refresh_dashboard(ReadContext {
            core: &core,
            plan: Some(&plan),
            preferences: Some(&preferences),
            owner_profile: &owner(),
            connection_generation: 1,
            form: &mut form,
            loaded_at: None,
            plan_error: None,
        });

        let today_entries = state.today_workouts();
        assert_eq!(today_entries.len(), 2);
        assert_eq!(
            today_entries
                .iter()
                .map(|entry| entry.workout.as_ref().unwrap().id)
                .collect::<Vec<_>>(),
            vec![20, 21]
        );
    }

    #[test]
    fn versioned_dto_separates_elapsed_moving_and_future_form() {
        let core = core(None);
        let plan = DashboardPlanReadInputs {
            scope: core.scope.clone(),
            plan_id: None,
            event_range: DashboardReadRange {
                oldest: monday_on_or_before(today()),
                newest: monday_on_or_before(today()) + Duration::weeks(5) - Duration::days(1),
            },
            events: Vec::new(),
            owner_folders: None,
            workouts: Vec::new(),
        };
        let preferences = AppPreferences::default();
        let mut form = EffectiveForm::default();
        let state = refresh_dashboard(ReadContext {
            core: &core,
            plan: Some(&plan),
            preferences: Some(&preferences),
            owner_profile: &owner(),
            connection_generation: 1,
            form: &mut form,
            loaded_at: None,
            plan_error: None,
        });
        let dto = DashboardStateV1::from(&state);
        let json = serde_json::to_value(&dto).unwrap();

        assert_eq!(json["schemaVersion"], 1);
        assert_eq!(json["recent"][0]["elapsedTimeSec"], 1620);
        assert_eq!(json["recent"][0]["movingTimeSec"], 1500);
        assert!(json["recent"][0]["movingPaceSecPerMi"].is_number());
        assert_eq!(json["fitness"]["dashProjected"], true);
        assert_eq!(json["fitness"]["days"][1]["projected"], true);
    }

    #[test]
    fn versioned_entry_retains_classified_kind_and_structured_steps() {
        let step = LeafStep::new(
            Some("T"),
            Some(900),
            None,
            None,
            Some(PaceBand::new(425.0, 435.0)),
            StepIntensity::Interval,
        );
        let workout = PlanWorkout {
            id: 8,
            folder_id: 12,
            day: 2,
            name: "Tempo".to_string(),
            description: None,
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Repeat(RepeatBlock {
                    reps: 2,
                    steps: vec![step],
                })],
            }),
        };
        let entry = DayEntry {
            date: today(),
            title: "Tempo".to_string(),
            state: crate::calendar_month::EntryState::Planned,
            zone: Some(runningcoach_domain::workout_model::Zone::T),
            race: false,
            planned_distance_m: Some(8_000.0),
            planned_time_sec: Some(3_000.0),
            event: None,
            workout: Some(workout),
            activity: None,
            de_emphasised: false,
            not_applied: false,
            from_applied_plan: true,
        };

        let json = serde_json::to_value(DashboardEntryV1::from(&entry)).unwrap();

        assert_eq!(json["kind"], "QUALITY");
        assert_eq!(json["fromAppliedPlan"], true);
        assert_eq!(json["steps"][0]["reps"], 2);
        assert_eq!(json["steps"][0]["steps"][0]["zone"], "T");
        assert_eq!(json["steps"][0]["steps"][0]["paceSecPerMi"][0], 425.0);
    }

    #[test]
    fn analysis_dto_retains_last_writable_count_on_a_new_failure() {
        use runningcoach_domain::suggestion::Suggestion;

        use crate::suggestions_summary::{CompletedSuggestions, SuggestionsSummaryPublisher};

        let publisher = SuggestionsSummaryPublisher::new();
        let scope = SuggestionsSummaryScope::new(4, "athlete", 9);
        let first = publisher.begin_load(scope.clone());
        let suggestion = Suggestion::new(
            "rule.volume",
            "A change",
            "cite",
            Some(3),
            Some(today()),
            None,
            true,
            None,
            None,
            None,
            None,
            "fingerprint",
        );
        publisher
            .complete_load(
                scope.clone(),
                first,
                Ok(CompletedSuggestions::new(vec![suggestion])),
            )
            .unwrap();
        assert_eq!(
            1,
            dashboard_analysis(&publisher.snapshot(), "athlete").writable_count
        );

        let second = publisher.begin_load(scope.clone());
        publisher
            .complete_load(scope, second, Err("analysis unavailable".to_string()))
            .unwrap();
        let dto = dashboard_analysis(&publisher.snapshot(), "athlete");
        assert_eq!(dto.state, dashboard_state::DashboardAnalysisStatus::Error);
        assert_eq!(dto.count, 1);
        assert_eq!(dto.writable_count, 1);
        assert_eq!(dto.error.as_deref(), Some("analysis unavailable"));
        assert_eq!(dto.rows.len(), 1);
    }

    #[test]
    fn newer_dashboard_generation_supersedes_an_older_commit() {
        let scope = DashboardReadScope {
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            selection_epoch: 2,
        };
        let state = DashboardHolderState {
            generation: 7,
            connection_generation: Some(3),
            selection_epoch: Some(scope.selection_epoch),
            ..Default::default()
        };
        let older = state.generation - 1;

        assert_ne!(older, state.generation);
        assert_eq!(
            DashboardScopeSnapshot {
                generation: state.generation,
                connection_generation: 3,
                selection_epoch: Some(2),
            },
            DashboardScopeSnapshot {
                generation: 7,
                connection_generation: state.connection_generation.unwrap(),
                selection_epoch: state.selection_epoch,
            }
        );
    }
}

/// Compose all Dashboard figures without performing I/O or any write.
pub fn refresh_dashboard(context: ReadContext<'_>) -> DashboardState {
    let core = context.core;
    let today = core.today;
    let preferences = context.preferences.cloned().unwrap_or_default();
    let form = context.form.refresh(
        context.connection_generation,
        context.owner_profile,
        &preferences.display,
    );
    let recent = filtered_recent_runs(&core.activities);
    let weeks = runningcoach_domain::analytics::weekly_volumes(
        &core.activities,
        core.activity_range.oldest,
        today,
    );
    let wellness_actual = core
        .wellness
        .iter()
        .filter(|record| record.date <= today)
        .cloned()
        .collect::<Vec<_>>();
    let wellness = wellness_series(&wellness_actual);
    let fitness = dashboard_fitness::fitness_view(&core.wellness, today, form.form_as_percent);
    let no_plan_applied = core.plan.training_plan_id.is_none();
    let preferences_unavailable = context.preferences.is_none();
    let mut local_record_missing = preferences_unavailable;
    let mut plan_unavailable = false;
    let mut owner_folders_degraded = false;
    let mut plan = None;
    let mut ceiling_m = None;

    if let Some(plan_input) = context.plan {
        if let Some(plan_id) = core.plan.training_plan_id {
            let local_record = preferences.plans.get(&plan_id.to_string()).cloned();
            let matching_local = local_record.as_ref().filter(|record| {
                record.folder_id == plan_id
                    && record.owner_id == core.scope.owner_id
                    && record.athlete_id == core.scope.athlete_id
            });
            local_record_missing = matching_local.is_none();

            let (folder, details, invalid) = match &plan_input.owner_folders {
                Some(Ok(folders)) => {
                    let matches = folders
                        .iter()
                        .filter(|folder| {
                            folder.id == plan_id
                                && folder.athlete_id.as_deref()
                                    == Some(core.scope.owner_id.as_str())
                        })
                        .collect::<Vec<_>>();
                    if matches.len() != 1 {
                        (None, None, true)
                    } else {
                        let folder = matches[0].clone();
                        match shared_plan_read::read(SharedPlanReadScope {
                            owner_id: core.scope.owner_id.clone(),
                            athlete_id: core.scope.athlete_id.clone(),
                            folder: folder.clone(),
                            applied_folder_id: Some(plan_id),
                            local_record: matching_local.cloned(),
                        }) {
                            SharedPlanRead::Found(found) => {
                                (Some(folder), Some(found.record), false)
                            }
                            SharedPlanRead::ProvenAbsent => (Some(folder), None, false),
                            SharedPlanRead::Foreign
                            | SharedPlanRead::Malformed(_)
                            | SharedPlanRead::Unreadable(_) => (None, None, true),
                        }
                    }
                }
                Some(Err(_)) => {
                    owner_folders_degraded = true;
                    // The oracle's narrow same-scope local fallback; no shared details are read
                    // and no foreign/local-only workout is inherited.
                    match matching_local {
                        Some(record) => (
                            Some(fallback_folder(
                                &core.plan,
                                core.scope.owner_id.as_str(),
                                plan_id,
                            )),
                            Some(record.clone()),
                            false,
                        ),
                        None => (None, None, true),
                    }
                }
                None => (None, None, true),
            };

            if invalid {
                plan_unavailable = true;
            } else if let Some(folder) = folder {
                let method = plan_record_analysis::training_method(details.as_ref());
                let analysed = plan_record_analysis::classify_plan(
                    &folder,
                    &plan_input.workouts,
                    details.as_ref(),
                    &method,
                );
                match analysed {
                    Ok(analysed) => {
                        plan = Some(project_plan(
                            &core.plan,
                            plan_input,
                            details.as_ref(),
                            Some(&analysed),
                            today,
                            &core.activities,
                            core.scope.owner_id.as_str(),
                            core.scope.athlete_id.as_str(),
                        ));
                        if method.volume_unit() == VolumeUnit::DistanceM {
                            ceiling_m = plan_record_analysis::plan_ceiling(
                                &preferences.settings(&core.scope.athlete_id),
                                VolumeUnit::DistanceM,
                                Some(&analysed),
                                true,
                                details.as_ref(),
                                false,
                            )
                            .or_else(|| details.as_ref().and_then(|record| record.peak_ceiling));
                        }
                    }
                    Err(_) => plan_unavailable = true,
                }
            }
        } else {
            plan = Some(project_plan(
                &core.plan,
                plan_input,
                None,
                None,
                today,
                &core.activities,
                core.scope.owner_id.as_str(),
                core.scope.athlete_id.as_str(),
            ));
        }
    } else {
        plan_unavailable = !no_plan_applied;
    }

    let readiness = dashboard_readiness::readiness_view(
        &core.wellness,
        today,
        plan.as_ref()
            .and_then(|plan| plan.upcoming.iter().find(|entry| entry.date == today))
            .and_then(|entry| entry.zone),
    );
    let plan_error = context.plan_error.clone().or_else(|| {
        if !no_plan_applied && owner_folders_degraded {
            Some("The owner folder list could not be refreshed; matching local plan data is retained.".to_string())
        } else if !no_plan_applied && preferences_unavailable {
            Some("Dashboard preferences could not be read.".to_string())
        } else {
            None
        }
    });
    plan_unavailable |= !no_plan_applied
        && (context.plan_error.is_some() || preferences_unavailable || owner_folders_degraded);

    DashboardState {
        athlete_id: core.scope.athlete_id.clone(),
        loading: false,
        error: plan_error,
        today: Some(today),
        recent,
        weeks,
        wellness,
        readiness: Some(readiness),
        fitness: Some(fitness),
        plan,
        plan_unavailable,
        no_plan_applied,
        ceiling_m,
        loaded_at: if plan_unavailable {
            None
        } else {
            context.loaded_at
        },
        local_record_missing,
        effective_form: form,
    }
}

fn fallback_folder(plan: &TrainingPlanDto, owner_id: &str, plan_id: i64) -> FolderSnapshot {
    FolderSnapshot {
        id: plan_id,
        name: plan
            .training_plan
            .as_ref()
            .map(|folder| folder.name.clone())
            .unwrap_or_else(|| "Plan".to_string()),
        start_date: plan
            .training_plan_start_date
            .as_deref()
            .and_then(|date| NaiveDate::parse_from_str(date, "%Y-%m-%d").ok()),
        description: None,
        athlete_id: Some(owner_id.to_string()),
        starting_ctl: None,
        starting_atl: None,
    }
}

#[allow(clippy::too_many_arguments)]
fn project_plan(
    plan: &TrainingPlanDto,
    input: &DashboardPlanReadInputs,
    record: Option<&runningcoach_data::preference_records::PlanRecord>,
    analysed: Option<&runningcoach_domain::analysed_plan::AnalysedPlan>,
    today: NaiveDate,
    activities: &[RunActivity],
    owner_id: &str,
    athlete_id: &str,
) -> PlanContext {
    let monday = monday_on_or_before(today);
    let last = monday + Duration::weeks(i64::from(PLANNED_WEEKS_AHEAD + 1)) - Duration::days(1);
    let moved_index = moved_events::of(record, input.plan_id, owner_id, athlete_id, &input.events);
    let recorded_deletions = record
        .map(|record| record.recorded_deletions())
        .unwrap_or_default();
    let events = calendar_event_ranges::overlapping(&input.events, monday, last)
        .into_iter()
        .filter(|event| {
            event
                .plan_workout_id
                .or_else(|| moved_index.get(&event.id).copied())
                .is_none_or(|workout_id| !recorded_deletions.contains(&workout_id))
        })
        .cloned()
        .collect::<Vec<_>>();
    let moved = moved_index
        .iter()
        .map(|(event, workout)| (*event, *workout))
        .collect();
    let workouts = analysed
        .into_iter()
        .flat_map(|plan| &plan.workouts)
        .map(|classified| (classified.workout.id, classified.workout.clone()))
        .collect::<std::collections::HashMap<_, _>>();
    let context = EntryContext {
        today,
        moved,
        walks_counted: plan_record_analysis::walks_counted_in(record),
        applied_folder_id: input.plan_id,
        prior_plan_names: std::collections::HashMap::new(),
        prior_plan_cutoff: record.and_then(|record| record.requested_start_date),
    };
    let this_weeks_runs = activities
        .iter()
        .filter(|activity| activity.start_date_local.date() >= monday)
        .cloned()
        .collect::<Vec<_>>();
    let entries = calendar_month::entries(&events, &this_weeks_runs, &workouts, &context)
        .into_iter()
        .map(|mut entry| {
            entry.from_applied_plan = entry.event.as_ref().is_some_and(|event| {
                event.plan_folder_id == input.plan_id || moved_index.contains_key(&event.id)
            });
            entry
        })
        .collect::<Vec<_>>();
    let this_week = entries
        .iter()
        .filter(|entry| entry.date >= monday && entry.date < monday + Duration::weeks(1))
        .cloned()
        .collect();
    let until = today + Duration::days(i64::from(UPCOMING_DAYS));
    let upcoming = entries
        .iter()
        .filter(|entry| entry.date >= today && entry.date < until && entry.state.planned())
        .cloned()
        .collect();
    let planned_weeks = input
        .plan_id
        .map(|_| {
            (1..=i64::from(PLANNED_WEEKS_AHEAD))
                .map(|offset| {
                    let start = monday + Duration::weeks(offset);
                    let distance = entries
                        .iter()
                        .filter(|entry| {
                            entry.date >= start
                                && entry.date < start + Duration::weeks(1)
                                && entry.state.planned()
                        })
                        .map(|entry| entry.planned_distance_m.unwrap_or(0.0))
                        .fold(0.0, |sum, value| sum + value);
                    (start, distance)
                })
                .collect()
        })
        .unwrap_or_default();
    let active_span = EventSpans::covering(&EventSpans::spans(&events), today)
        .into_iter()
        .find(|span| span.kind.illness())
        .cloned();
    let season = analysed.and_then(|analysed| {
        season::season_of(
            analysed,
            plan.training_plan
                .as_ref()
                .map(|folder| folder.name.as_str()),
            record,
            today,
        )
    });
    let plan_week = plan
        .training_plan_start_date
        .as_deref()
        .and_then(|start| NaiveDate::parse_from_str(start, "%Y-%m-%d").ok())
        .zip(analysed)
        .and_then(|(start, analysed)| {
            analysed
                .workouts
                .iter()
                .map(|workout| workout.workout.day)
                .max()
                .and_then(|last_day| {
                    crate::dashboard_figures::plan_week(
                        start,
                        last_day,
                        today,
                        record.and_then(|record| record.requested_start_date),
                    )
                })
        });
    let classified_by_id = analysed
        .into_iter()
        .flat_map(|plan| &plan.workouts)
        .map(|classified| (classified.workout.id, classified.clone()))
        .collect::<std::collections::HashMap<_, _>>();
    let workout_by_event = input
        .events
        .iter()
        .filter_map(|event| {
            let id = event
                .plan_workout_id
                .or_else(|| moved_index.get(&event.id).copied())?;
            classified_by_id
                .get(&id)
                .cloned()
                .map(|workout| (event.id, workout))
        })
        .collect::<std::collections::HashMap<_, _>>();
    let week_splits = crate::dashboard_figures::week_splits(activities, |activity| {
        activity
            .paired_event_id
            .and_then(|event| workout_by_event.get(&event).cloned())
    });

    PlanContext {
        plan_id: input.plan_id,
        plan_name: plan
            .training_plan
            .as_ref()
            .map(|folder| folder.name.clone()),
        this_week,
        upcoming,
        planned_weeks,
        paces: analysed.map_or_else(
            || runningcoach_domain::workout_classifier::labelled_paces(&input.workouts),
            |plan| plan.paces.clone(),
        ),
        active_span,
        plan_week,
        season,
        week_splits,
        split_coverage_start: input.event_range.oldest,
        paces_estimated: record.is_some_and(|record| record.paces_estimated),
        paces_projected: record
            .and_then(|record| record.fitness_anchor.as_ref())
            .is_some_and(|anchor| anchor.projected),
        paces_start_date: record.and_then(|record| record.requested_start_date),
        paces_before_start: record
            .and_then(|record| record.requested_start_date)
            .is_some_and(|start| start > today),
    }
}
