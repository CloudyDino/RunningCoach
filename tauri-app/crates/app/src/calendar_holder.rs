//! Read-only Calendar holder. It owns request generations, scoped reads, selection and the
//! committed projection; Tauri and Wasm expose only its narrow intents.

use std::collections::{BTreeSet, HashMap, HashSet};
use std::sync::{Arc, Mutex, MutexGuard};

use chrono::{Datelike, NaiveDate};
use runningcoach_data::dtos::TrainingPlanDto;
use runningcoach_data::maybe_send::{MaybeSend, MaybeSync, SharedFn};
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::folder_calendar::{folder_calendar, FolderCalendar};
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use serde::{Deserialize, Serialize};

use crate::app_session::AppSession;
use crate::calendar_month::{
    build_month, CalendarRevision, CalendarSelection, EntryContext, MonthInput, MonthReadWindows,
    SelectionKey, UnappliedPlan,
};
use crate::calendar_session::{
    AppCalendarSession, CalendarPlanContext, CalendarPlanReadScope, CalendarPlanReads,
    CalendarSession, CalendarSessionError,
};
use crate::calendar_state::{
    CalendarAlignment, CalendarFolder, CalendarNotice, CalendarReadFailure, CalendarState,
    CalendarStateRevisionV1, CalendarStateV1,
};
use crate::connected_session::SessionCommitToken;
use crate::preference_read_resources::preference_read_resources_for_plans;
use crate::shared_plan_read::SharedCalendarPlanReads;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CalendarShowMonthRequestV1 {
    pub month: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CalendarSelectFolderRequestV1 {
    #[serde(default)]
    pub folder_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CalendarSelectEntryRequestV1 {
    #[serde(default)]
    pub key: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarCommandErrorV1 {
    pub code: String,
    pub message: String,
}

impl CalendarCommandErrorV1 {
    fn invalid_input(message: impl Into<String>) -> Self {
        Self {
            code: "INVALID_INPUT".to_string(),
            message: message.into(),
        }
    }

    fn rejected(message: impl Into<String>) -> Self {
        Self {
            code: "REJECTED".to_string(),
            message: message.into(),
        }
    }

    fn closed() -> Self {
        Self {
            code: "SESSION_CLOSED".to_string(),
            message: "This session is no longer active. Refresh and try again.".to_string(),
        }
    }

    pub fn unavailable() -> Self {
        Self {
            code: "UNAVAILABLE".to_string(),
            message: "Calendar is not available for this session.".to_string(),
        }
    }
}

#[derive(Debug, Clone)]
struct CalendarMonthRead {
    month: NaiveDate,
    events: Vec<CalendarEvent>,
    activities: Vec<RunActivity>,
    detail_notices: Vec<CalendarNotice>,
}

#[derive(Clone)]
struct FolderRead {
    folder: Option<FolderSnapshot>,
    workouts: Vec<PlanWorkout>,
    plan: CalendarPlanContext,
    preference_notice: Option<CalendarNotice>,
}

#[derive(Clone)]
struct ReadToken {
    session: SessionCommitToken,
    athlete_id: String,
    selection_epoch: i64,
    refresh_request: u64,
    month_request: u64,
    folder_request: u64,
}

#[derive(Default)]
struct HolderData {
    state: CalendarState,
    training_plan: Option<TrainingPlanDto>,
    owner_folders: Vec<FolderSnapshot>,
    folder_read: Option<FolderRead>,
    month_read: Option<CalendarMonthRead>,
    refresh_request: u64,
    month_request: u64,
    folder_request: u64,
    source_revision: u64,
}

struct RefreshCommit {
    plan: TrainingPlanDto,
    folders: Vec<FolderSnapshot>,
    today: NaiveDate,
    month: NaiveDate,
    applied: Option<i64>,
    selected: Option<i64>,
    folder_read: FolderRead,
    month_read: CalendarMonthRead,
}

/// One connection's Calendar reader. State mutations are short; all I/O happens without the
/// holder lock. Native callers may share this object across Tauri commands.
pub struct CalendarHolder {
    session: Arc<dyn CalendarSession>,
    plan_reads: Arc<dyn CalendarPlanReads>,
    data: Mutex<HolderData>,
    listener: Mutex<Option<Arc<SharedFn<(), ()>>>>,
}

impl CalendarHolder {
    #[cfg_attr(target_arch = "wasm32", allow(clippy::arc_with_non_send_sync))]
    pub fn from_session(session: Arc<AppSession>) -> Self {
        Self::new(
            Arc::new(AppCalendarSession::new(session)),
            Arc::new(SharedCalendarPlanReads),
        )
    }

    pub fn new(session: Arc<dyn CalendarSession>, plan_reads: Arc<dyn CalendarPlanReads>) -> Self {
        Self {
            session,
            plan_reads,
            data: Mutex::new(HolderData::default()),
            listener: Mutex::new(None),
        }
    }

    /// Installs the state publisher owned by the active platform runtime.
    pub fn set_listener<F>(&self, listener: F)
    where
        F: Fn() + MaybeSend + MaybeSync + 'static,
    {
        *lock(&self.listener) = Some(Arc::new(move |()| listener()));
    }

    pub fn snapshot(&self) -> CalendarStateV1 {
        let mut state = lock(&self.data).state.clone();
        self.mask_other_selection(&mut state);
        CalendarStateV1::from(&state)
    }

    pub fn revision(&self) -> CalendarStateRevisionV1 {
        CalendarStateRevisionV1 {
            generation: self.session.commit_token().generation(),
            revision: lock(&self.data).state.revision,
        }
    }

    pub async fn refresh_calendar(
        &self,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.invalidate_other_selection();
        let token = self.begin_refresh(None);
        self.load_refresh(token).await
    }

    pub async fn show_month(
        &self,
        request: CalendarShowMonthRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.invalidate_other_selection();
        let month = parse_month(&request.month)?;
        let current = {
            let data = lock(&self.data);
            (data.state.month, data.month_read.is_some())
        };
        if current.0 == Some(month) && current.1 {
            self.mutate_state(|state| {
                state.dismissed = false;
                touch_revision(state);
            });
            return Ok(self.revision());
        }
        if current.1 {
            let token = self.begin_month(month);
            self.load_month(token).await
        } else {
            let token = self.begin_refresh(Some(month));
            self.load_refresh(token).await
        }
    }

    pub async fn select_folder(
        &self,
        request: CalendarSelectFolderRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.invalidate_other_selection();
        let folder_id = request
            .folder_id
            .as_deref()
            .map(|id| {
                id.parse::<i64>().ok().filter(|id| *id > 0).ok_or_else(|| {
                    CalendarCommandErrorV1::invalid_input("The folder id is invalid.")
                })
            })
            .transpose()?;
        let needs_refresh = {
            let data = lock(&self.data);
            let initialized = data.training_plan.is_some();
            if initialized
                && folder_id
                    .is_some_and(|id| !data.owner_folders.iter().any(|folder| folder.id == id))
            {
                return Err(CalendarCommandErrorV1::rejected(
                    "The folder is not available to this connection.",
                ));
            }
            data.month_read.is_none() || data.training_plan.is_none()
        };
        if needs_refresh {
            let token = self.begin_refresh(None);
            self.load_refresh(token).await?;
            if folder_id.is_some_and(|id| {
                !lock(&self.data)
                    .owner_folders
                    .iter()
                    .any(|folder| folder.id == id)
            }) {
                return Err(CalendarCommandErrorV1::rejected(
                    "The folder is not available to this connection.",
                ));
            }
        }
        let token = self.begin_folder(folder_id);
        self.load_folder(token).await
    }

    pub async fn select_entry(
        &self,
        request: CalendarSelectEntryRequestV1,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        self.invalidate_other_selection();
        let key = request
            .key
            .filter(|key| !key.is_empty())
            .map(|key| {
                SelectionKey::parse_opaque(&key).ok_or_else(|| {
                    CalendarCommandErrorV1::invalid_input("The entry key is invalid.")
                })
            })
            .transpose()?;
        {
            let mut data = lock(&self.data);
            let selection = match key.as_ref() {
                None => None,
                Some(key) => selection_for_key(&data.state, key),
            };
            if key.is_some() && selection.is_none() {
                return Ok(self.revision_locked(&data));
            }
            data.state.select(selection);
            touch_revision(&mut data.state);
        }
        self.publish();
        Ok(self.revision())
    }

    fn begin_refresh(&self, requested_month: Option<NaiveDate>) -> ReadToken {
        let athlete_id = self.session.athlete_id();
        let selection_epoch = self.session.selection_epoch();
        let session = self.session.commit_token();
        let (refresh_request, month_request, folder_request) = {
            let mut data = lock(&self.data);
            data.refresh_request = data.refresh_request.wrapping_add(1);
            data.month_request = data.month_request.wrapping_add(1);
            data.folder_request = data.folder_request.wrapping_add(1);
            if data.state.athlete_id.as_deref() != Some(&athlete_id)
                || data.state.read_revision.selection_epoch != selection_epoch as u64
            {
                data.state.athlete_id = Some(athlete_id.clone());
                data.state.projection = None;
                data.state.selection = None;
                data.state.dismissed = false;
                data.month_read = None;
                data.folder_read = None;
                data.training_plan = None;
            }
            data.state.month = requested_month.or(data.state.month);
            data.state.loading = true;
            data.state.error = None;
            touch_revision(&mut data.state);
            (
                data.refresh_request,
                data.month_request,
                data.folder_request,
            )
        };
        self.publish();
        ReadToken {
            session,
            athlete_id,
            selection_epoch,
            refresh_request,
            month_request,
            folder_request,
        }
    }

    fn begin_month(&self, month: NaiveDate) -> ReadToken {
        let athlete_id = self.session.athlete_id();
        let selection_epoch = self.session.selection_epoch();
        let session = self.session.commit_token();
        let (refresh_request, month_request, folder_request) = {
            let mut data = lock(&self.data);
            data.month_request = data.month_request.wrapping_add(1);
            data.state.month = Some(month);
            data.state.dismissed = false;
            data.state.loading = true;
            data.state.error = None;
            touch_revision(&mut data.state);
            (
                data.refresh_request,
                data.month_request,
                data.folder_request,
            )
        };
        self.publish();
        ReadToken {
            session,
            athlete_id,
            selection_epoch,
            refresh_request,
            month_request,
            folder_request,
        }
    }

    fn begin_folder(&self, folder_id: Option<i64>) -> ReadToken {
        let athlete_id = self.session.athlete_id();
        let selection_epoch = self.session.selection_epoch();
        let session = self.session.commit_token();
        let (refresh_request, month_request, folder_request) = {
            let mut data = lock(&self.data);
            data.folder_request = data.folder_request.wrapping_add(1);
            data.state.selected_folder_id = folder_id;
            data.state.selection_followed_applied = false;
            data.state.dismissed = false;
            data.state.loading = true;
            data.state.error = None;
            touch_revision(&mut data.state);
            (
                data.refresh_request,
                data.month_request,
                data.folder_request,
            )
        };
        self.publish();
        ReadToken {
            session,
            athlete_id,
            selection_epoch,
            refresh_request,
            month_request,
            folder_request,
        }
    }

    async fn load_refresh(
        &self,
        token: ReadToken,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        let plan = match self.session.training_plan(token.athlete_id.clone()).await {
            Ok(plan) => plan,
            Err(error) => return self.fail_read(&token, error),
        };
        let folders = match self.session.owner_folders().await {
            Ok(folders) => folders,
            Err(error) => return self.fail_read(&token, error),
        };
        let today = self.session.today(&plan);
        let month = lock(&self.data)
            .state
            .month
            .unwrap_or_else(|| today.with_day(1).expect("today is in a valid month"));
        let applied = plan.training_plan_id.or_else(|| {
            plan.training_plan
                .as_ref()
                .map(|folder| folder.id)
                .filter(|id| *id > 0)
        });
        let selected = {
            let data = lock(&self.data);
            let previous = data.state.selected_folder_id;
            let followed = data.state.selection_followed_applied;
            if followed
                || previous.is_none()
                || !folders.iter().any(|folder| Some(folder.id) == previous)
            {
                applied.filter(|id| folders.iter().any(|folder| folder.id == *id))
            } else {
                previous
            }
        };
        let month_read = match self.read_month(&token, month, today).await {
            Ok(month_read) => month_read,
            Err(error) => return self.fail_read(&token, error),
        };
        let folder_read = match self
            .read_folder(
                &token,
                &folders,
                selected,
                applied,
                month_read.events.iter().map(|event| event.id).collect(),
            )
            .await
        {
            Ok(folder_read) => folder_read,
            Err(error) => return self.fail_read(&token, error),
        };
        self.commit_refresh(
            &token,
            RefreshCommit {
                plan,
                folders,
                today,
                month,
                applied,
                selected,
                folder_read,
                month_read,
            },
        );
        self.revision_or_closed(&token)
    }

    async fn load_month(
        &self,
        token: ReadToken,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        let (folders, applied, selected, today, month) = {
            let data = lock(&self.data);
            (
                data.owner_folders.clone(),
                data.state.applied_folder_id,
                data.state.selected_folder_id,
                data.state.today,
                data.state.month,
            )
        };
        let Some((today, month)) = today.zip(month) else {
            return self.refresh_calendar().await;
        };
        let month_read = match self.read_month(&token, month, today).await {
            Ok(month_read) => month_read,
            Err(error) => return self.fail_read(&token, error),
        };
        let folder_read = match self
            .read_folder(
                &token,
                &folders,
                selected,
                applied,
                month_read.events.iter().map(|event| event.id).collect(),
            )
            .await
        {
            Ok(folder_read) => folder_read,
            Err(error) => return self.fail_read(&token, error),
        };
        if self.commit_source(&token, |data| {
            data.folder_read = Some(folder_read.clone());
            data.month_read = Some(month_read.clone());
            data.state.month = Some(month);
            data.state.folders = folders
                .iter()
                .map(|folder| CalendarFolder {
                    id: folder.id,
                    name: folder.name.clone(),
                    method: folder_read.plan.methods.get(&folder.id).cloned(),
                })
                .collect();
            data.state.projection = Some(project_from(
                &Some(folder_read.clone()),
                &month_read,
                selected,
                applied,
                today,
                CalendarRevision {
                    selection_epoch: token.selection_epoch as u64,
                    month_request: token.month_request,
                    folder_request: token.folder_request,
                    source_revision: data.source_revision,
                },
            ));
            data.state.notices = merged_notices(&data.folder_read, &month_read);
            data.state.alignment = folder_alignment(
                data.folder_read
                    .as_ref()
                    .and_then(|read| read.folder.as_ref()),
            );
            if let (Some(selection), Some(projection)) =
                (data.state.selection.clone(), data.state.projection.as_ref())
            {
                data.state.selection = reproject_selection(selection, &projection.weeks);
            }
        }) {
            self.publish();
        }
        self.revision_or_closed(&token)
    }

    async fn load_folder(
        &self,
        token: ReadToken,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        let (folders, applied, selected, today, month_read) = {
            let data = lock(&self.data);
            (
                data.owner_folders.clone(),
                data.state.applied_folder_id,
                data.state.selected_folder_id,
                data.state.today,
                data.month_read.clone(),
            )
        };
        let Some((today, month_read)) = today.zip(month_read) else {
            return self.refresh_calendar().await;
        };
        let folder_read = match self
            .read_folder(
                &token,
                &folders,
                selected,
                applied,
                month_read.events.iter().map(|event| event.id).collect(),
            )
            .await
        {
            Ok(folder_read) => folder_read,
            Err(error) => return self.fail_read(&token, error),
        };
        if self.commit_source(&token, |data| {
            data.folder_read = Some(folder_read.clone());
            data.state.alignment = folder_alignment(folder_read.folder.as_ref());
            data.state.folders = folders
                .iter()
                .map(|folder| CalendarFolder {
                    id: folder.id,
                    name: folder.name.clone(),
                    method: folder_read.plan.methods.get(&folder.id).cloned(),
                })
                .collect();
            data.state.projection = Some(project_from(
                &Some(folder_read.clone()),
                &month_read,
                selected,
                applied,
                today,
                CalendarRevision {
                    selection_epoch: token.selection_epoch as u64,
                    month_request: token.month_request,
                    folder_request: token.folder_request,
                    source_revision: data.source_revision,
                },
            ));
            data.state.notices = merged_notices(&data.folder_read, &month_read);
            if let (Some(selection), Some(projection)) =
                (data.state.selection.clone(), data.state.projection.as_ref())
            {
                data.state.selection = reproject_selection(selection, &projection.weeks);
            }
        }) {
            self.publish();
        }
        self.revision_or_closed(&token)
    }

    async fn read_folder(
        &self,
        token: &ReadToken,
        folders: &[FolderSnapshot],
        selected: Option<i64>,
        applied: Option<i64>,
        event_ids: HashSet<i64>,
    ) -> Result<FolderRead, CalendarSessionError> {
        let folder = selected.and_then(|id| folders.iter().find(|folder| folder.id == id).cloned());
        let resources = preference_read_resources_for_plans(
            &token.athlete_id,
            Some(&self.session.owner_id()),
            folders.iter().map(|folder| folder.id),
        );
        let (preferences, preference_notice) = match self.session.preferences(resources).await {
            Ok(preferences) => (preferences, None),
            Err(CalendarSessionError::Preferences { missing }) => (
                AppPreferences::default(),
                (!missing).then_some(CalendarNotice::PreferencesUnreadable),
            ),
            Err(error) => return Err(error),
        };
        let workouts = if let Some(folder_id) = selected {
            self.session.folder_workouts(folder_id).await?
        } else {
            Vec::new()
        };
        let plan = self.plan_reads.read(CalendarPlanReadScope {
            owner_id: self.session.owner_id(),
            athlete_id: token.athlete_id.clone(),
            connected_athlete_ids: self.session.athlete_ids(),
            folders: folders.to_vec(),
            event_ids,
            selected_folder_id: selected,
            applied_folder_id: applied,
            preferences: preferences.clone(),
        });
        Ok(FolderRead {
            folder,
            workouts,
            plan,
            preference_notice,
        })
    }

    async fn read_month(
        &self,
        token: &ReadToken,
        month: NaiveDate,
        today: NaiveDate,
    ) -> Result<CalendarMonthRead, CalendarSessionError> {
        let windows = MonthReadWindows::for_month(month);
        let mut events = Vec::new();
        if let Some(last) = windows.earlier_span_last {
            events.extend(
                self.session
                    .events(token.athlete_id.clone(), windows.earlier_span_first, last)
                    .await?,
            );
        }
        events.extend(
            self.session
                .events(
                    token.athlete_id.clone(),
                    windows.paired_first,
                    windows.paired_last,
                )
                .await?,
        );
        events = dedupe_events(events);
        let activities_newest = windows.paired_last.min(today);
        let activities = if windows.paired_first > activities_newest {
            Vec::new()
        } else {
            self.session
                .activities(
                    token.athlete_id.clone(),
                    windows.paired_first,
                    activities_newest,
                )
                .await?
        };
        let workout_event_ids: HashSet<i64> = events
            .iter()
            .filter(|event| event.category == CalendarEvent::WORKOUT)
            .map(|event| event.id)
            .collect();
        let detail_ids: BTreeSet<String> = activities
            .iter()
            .filter(|activity| {
                activity
                    .paired_event_id
                    .is_some_and(|id| workout_event_ids.contains(&id))
            })
            .map(|activity| activity.id.clone())
            .collect();
        let (activities, detail_notices) = if detail_ids.is_empty() {
            (activities, Vec::new())
        } else {
            match self
                .session
                .with_intervals(
                    token.athlete_id.clone(),
                    activities.clone(),
                    detail_ids.clone(),
                )
                .await
            {
                Ok(activities) => (activities, Vec::new()),
                Err(_) => (activities, vec![CalendarNotice::ActivityDetailsUnavailable]),
            }
        };
        Ok(CalendarMonthRead {
            month,
            events,
            activities,
            detail_notices,
        })
    }

    fn commit_refresh(&self, token: &ReadToken, commit: RefreshCommit) {
        let RefreshCommit {
            plan,
            folders,
            today,
            month,
            applied,
            selected,
            folder_read,
            month_read,
        } = commit;
        if self.commit_source(token, |data| {
            data.training_plan = Some(plan);
            data.owner_folders = folders.clone();
            data.folder_read = Some(folder_read.clone());
            data.month_read = Some(month_read.clone());
            data.state.today = Some(today);
            data.state.month = Some(month);
            data.state.applied_folder_id = applied;
            data.state.selected_folder_id = selected;
            data.state.selection_followed_applied = selected == applied;
            data.state.folders = folders
                .iter()
                .map(|folder| CalendarFolder {
                    id: folder.id,
                    name: folder.name.clone(),
                    method: folder_read.plan.methods.get(&folder.id).cloned(),
                })
                .collect();
            data.state.alignment = folder_alignment(folder_read.folder.as_ref());
            data.state.projection = Some(project_from(
                &Some(folder_read),
                &month_read,
                selected,
                applied,
                today,
                CalendarRevision {
                    selection_epoch: token.selection_epoch as u64,
                    month_request: token.month_request,
                    folder_request: token.folder_request,
                    source_revision: data.source_revision,
                },
            ));
            data.state.notices = merged_notices(&data.folder_read, &month_read);
            if let (Some(selection), Some(projection)) =
                (data.state.selection.clone(), data.state.projection.as_ref())
            {
                data.state.selection = reproject_selection(selection, &projection.weeks);
            }
        }) {
            self.publish();
        }
    }

    fn commit_source(&self, token: &ReadToken, update: impl FnOnce(&mut HolderData)) -> bool {
        if !self.session.is_commit_current(&token.session)
            || self.session.athlete_id() != token.athlete_id
            || self.session.selection_epoch() != token.selection_epoch
        {
            return false;
        }
        let mut data = lock(&self.data);
        if data.refresh_request != token.refresh_request
            || data.month_request != token.month_request
            || data.folder_request != token.folder_request
        {
            return false;
        }
        data.source_revision = data.source_revision.wrapping_add(1);
        update(&mut data);
        data.state.loading = false;
        data.state.error = None;
        data.state.read_revision = CalendarRevision {
            selection_epoch: token.selection_epoch as u64,
            month_request: token.month_request,
            folder_request: token.folder_request,
            source_revision: data.source_revision,
        };
        touch_revision(&mut data.state);
        true
    }

    fn fail_read(
        &self,
        token: &ReadToken,
        _error: CalendarSessionError,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        if self.commit_failure(token) {
            self.publish();
        }
        self.revision_or_closed(token)
    }

    fn commit_failure(&self, token: &ReadToken) -> bool {
        if !self.session.is_commit_current(&token.session)
            || self.session.athlete_id() != token.athlete_id
            || self.session.selection_epoch() != token.selection_epoch
        {
            return false;
        }
        let mut data = lock(&self.data);
        if data.refresh_request != token.refresh_request
            || data.month_request != token.month_request
            || data.folder_request != token.folder_request
        {
            return false;
        }
        data.state.loading = false;
        data.state.error = Some(CalendarReadFailure::generic());
        data.state.projection = None;
        data.state.selection = None;
        data.month_read = None;
        touch_revision(&mut data.state);
        true
    }

    fn revision_or_closed(
        &self,
        token: &ReadToken,
    ) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
        if !self.session.is_commit_current(&token.session)
            && self.session.commit_token().generation() != token.session.generation()
        {
            return Err(CalendarCommandErrorV1::closed());
        }
        self.invalidate_other_selection();
        Ok(self.revision())
    }

    fn revision_locked(&self, data: &HolderData) -> CalendarStateRevisionV1 {
        CalendarStateRevisionV1 {
            generation: self.session.commit_token().generation(),
            revision: data.state.revision,
        }
    }

    fn mutate_state(&self, update: impl FnOnce(&mut CalendarState)) {
        update(&mut lock(&self.data).state);
        self.publish();
    }

    fn invalidate_other_selection(&self) -> bool {
        let athlete_id = self.session.athlete_id();
        let selection_epoch = self.session.selection_epoch() as u64;
        let invalidated = {
            let mut data = lock(&self.data);
            if data.state.athlete_id.as_deref() == Some(&athlete_id)
                && data.state.read_revision.selection_epoch == selection_epoch
            {
                false
            } else {
                data.state.athlete_id = Some(athlete_id);
                data.state.today = None;
                data.state.applied_folder_id = None;
                data.state.selected_folder_id = None;
                data.state.selection_followed_applied = true;
                data.state.alignment = CalendarAlignment::Empty;
                data.state.projection = None;
                data.state.selection = None;
                data.state.dismissed = false;
                data.state.loading = false;
                data.state.error = None;
                data.state.notices.clear();
                data.state.read_revision.selection_epoch = selection_epoch;
                data.training_plan = None;
                data.folder_read = None;
                data.month_read = None;
                touch_revision(&mut data.state);
                true
            }
        };
        if invalidated {
            self.publish();
        }
        invalidated
    }

    fn mask_other_selection(&self, state: &mut CalendarState) {
        let athlete_id = self.session.athlete_id();
        let selection_epoch = self.session.selection_epoch() as u64;
        if state.athlete_id.as_deref() == Some(&athlete_id)
            && state.read_revision.selection_epoch == selection_epoch
        {
            return;
        }
        state.athlete_id = Some(athlete_id);
        state.today = None;
        state.applied_folder_id = None;
        state.selected_folder_id = None;
        state.alignment = CalendarAlignment::Empty;
        state.projection = None;
        state.selection = None;
        state.dismissed = false;
        state.loading = false;
        state.error = None;
        state.notices.clear();
        state.read_revision.selection_epoch = selection_epoch;
    }

    fn publish(&self) {
        if let Some(listener) = lock(&self.listener).clone() {
            listener(());
        }
    }
}

fn parse_month(value: &str) -> Result<NaiveDate, CalendarCommandErrorV1> {
    let month = NaiveDate::parse_from_str(value, "%Y-%m-%d")
        .map_err(|_| CalendarCommandErrorV1::invalid_input("The month must be YYYY-MM-01."))?;
    if month.day() != 1 {
        return Err(CalendarCommandErrorV1::invalid_input(
            "The month must be the first day of a month.",
        ));
    }
    Ok(month)
}

fn selection_for_key(state: &CalendarState, key: &SelectionKey) -> Option<CalendarSelection> {
    state.projection.as_ref().and_then(|projection| {
        projection
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .find(|entry| entry.key().as_ref() == Some(key))
            .cloned()
            .map(Box::new)
            .map(CalendarSelection::Entry)
            .or_else(|| {
                projection
                    .weeks
                    .iter()
                    .flat_map(|week| &week.days)
                    .flat_map(|day| &day.spans)
                    .find(|span| span.key() == *key)
                    .cloned()
                    .map(CalendarSelection::Span)
            })
    })
}

fn project_from(
    folder_read: &Option<FolderRead>,
    month_read: &CalendarMonthRead,
    selected: Option<i64>,
    applied: Option<i64>,
    today: NaiveDate,
    revision: CalendarRevision,
) -> crate::calendar_month::MonthProjection {
    let (matched_workouts, unapplied, context, deleted_workouts) = match folder_read {
        Some(read) => {
            let aligned = read
                .folder
                .as_ref()
                .map(|folder| folder_calendar(folder, &read.workouts));
            let dated = match aligned {
                Some(FolderCalendar::Aligned { dated }) => Some(dated),
                _ => None,
            };
            let matched_workouts = read
                .workouts
                .iter()
                .filter(|workout| !read.plan.deleted_workouts.contains(&workout.id))
                .cloned()
                .map(|workout| (workout.id, workout))
                .collect::<HashMap<_, _>>();
            let unapplied = if selected != applied {
                dated.map(|dated| UnappliedPlan {
                    folder_id: selected.unwrap_or_default(),
                    dated,
                    applied_folder_id: applied,
                    applied_moved: read.plan.applied_moved.clone(),
                })
            } else {
                None
            };
            (
                matched_workouts,
                unapplied,
                EntryContext {
                    today,
                    moved: read.plan.moved.clone(),
                    walks_counted: read.plan.walks_counted,
                    applied_folder_id: applied,
                    prior_plan_names: read.plan.prior_plan_names.clone(),
                    prior_plan_cutoff: read.plan.prior_plan_cutoff,
                },
                read.plan.deleted_workouts.clone(),
            )
        }
        None => (
            HashMap::new(),
            None,
            EntryContext {
                today,
                ..Default::default()
            },
            HashSet::new(),
        ),
    };
    let events = month_read
        .events
        .iter()
        .filter(|event| {
            event
                .plan_workout_id
                .is_none_or(|id| !deleted_workouts.contains(&id))
        })
        .cloned()
        .collect();
    build_month(MonthInput {
        month: month_read.month,
        events,
        activities: month_read.activities.clone(),
        matched_workouts,
        context,
        unapplied,
        revision,
    })
}

fn merged_notices(
    folder_read: &Option<FolderRead>,
    month_read: &CalendarMonthRead,
) -> Vec<CalendarNotice> {
    let mut notices = Vec::new();
    if folder_read
        .as_ref()
        .is_some_and(|read| read.folder.is_some() && !read.plan.settings_known)
    {
        notices.push(CalendarNotice::PlanSettingsUnknown);
    }
    if folder_read
        .as_ref()
        .and_then(|read| read.preference_notice.clone())
        .is_some()
    {
        notices.push(CalendarNotice::PreferencesUnreadable);
    }
    notices.extend(month_read.detail_notices.clone());
    notices
}

fn folder_alignment(folder: Option<&FolderSnapshot>) -> CalendarAlignment {
    match folder {
        None => CalendarAlignment::Empty,
        Some(folder) => match folder_calendar(folder, &[]) {
            FolderCalendar::Aligned { .. } => CalendarAlignment::Aligned,
            FolderCalendar::Misaligned { error } => CalendarAlignment::Misaligned(error),
        },
    }
}

fn dedupe_events(events: Vec<CalendarEvent>) -> Vec<CalendarEvent> {
    let mut seen = HashSet::new();
    let mut deduplicated = events
        .into_iter()
        .rev()
        .filter(|event| seen.insert(event.id))
        .collect::<Vec<_>>();
    deduplicated.reverse();
    deduplicated
}

fn touch_revision(state: &mut CalendarState) {
    state.revision = state.revision.wrapping_add(1);
}

fn reproject_selection(
    selection: CalendarSelection,
    weeks: &[crate::calendar_month::CalendarWeek],
) -> Option<CalendarSelection> {
    match selection {
        CalendarSelection::Span(previous) => weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.spans)
            .find(|span| span.span.event_id == previous.span.event_id)
            .cloned()
            .map(CalendarSelection::Span)
            .or_else(|| {
                (previous.span.kind != runningcoach_domain::span_kind::SpanKind::Away)
                    .then_some(CalendarSelection::Span(previous))
            }),
        entry => Some(entry.reproject(weeks)),
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use std::future::{ready, Future};
    use std::task::{Context, Poll, Waker};

    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::preference_records::{
        DeletedWorkoutRecord, MovedEventRecord, PlanRecord,
    };
    use runningcoach_data::reservation::ResourceSet;
    use runningcoach_domain::calendar_event::CalendarEvent;
    use runningcoach_domain::folder_snapshot::FolderSnapshot;
    use runningcoach_domain::plan_workout::PlanWorkout;

    use crate::calendar_state::CalendarSelectionV1;
    use crate::preference_read_resources::preference_read_resources_for_plans;
    use crate::selected_athlete_session::SelectionCommitToken;

    use super::*;

    #[derive(Clone)]
    struct FakeState {
        owner_id: String,
        athlete_id: String,
        connected: Vec<String>,
        epoch: i64,
        generation: u64,
        today: NaiveDate,
        plan: TrainingPlanDto,
        folders: Vec<FolderSnapshot>,
        workouts: HashMap<i64, Vec<PlanWorkout>>,
        events: Vec<CalendarEvent>,
        activities: Vec<RunActivity>,
        preferences: AppPreferences,
        preference_failure: Option<bool>,
        fail_plan: bool,
        fail_details: bool,
        calls: Vec<String>,
        preference_scopes: Vec<ResourceSet>,
        event_windows: Vec<(NaiveDate, NaiveDate)>,
        activity_windows: Vec<(NaiveDate, NaiveDate)>,
        detail_ids: Vec<BTreeSet<String>>,
    }

    struct FakeCalendarSession {
        state: Arc<Mutex<FakeState>>,
    }

    impl FakeCalendarSession {
        fn new() -> Self {
            Self {
                state: Arc::new(Mutex::new(base_state())),
            }
        }

        fn state(&self) -> Arc<Mutex<FakeState>> {
            Arc::clone(&self.state)
        }

        fn select(&self, athlete_id: &str) {
            let mut state = lock(&self.state);
            if state.athlete_id != athlete_id {
                state.athlete_id = athlete_id.to_string();
                state.epoch = state.epoch.wrapping_add(1);
            }
        }
    }

    impl CalendarSession for FakeCalendarSession {
        fn owner_id(&self) -> String {
            lock(&self.state).owner_id.clone()
        }

        fn athlete_id(&self) -> String {
            lock(&self.state).athlete_id.clone()
        }

        fn athlete_ids(&self) -> Vec<String> {
            lock(&self.state).connected.clone()
        }

        fn selection_epoch(&self) -> i64 {
            lock(&self.state).epoch
        }

        fn commit_token(&self) -> SessionCommitToken {
            let state = lock(&self.state);
            SessionCommitToken::new(
                state.generation,
                SelectionCommitToken {
                    athlete_id: state.athlete_id.clone(),
                    epoch: state.epoch,
                },
            )
        }

        fn is_commit_current(&self, token: &SessionCommitToken) -> bool {
            let current = self.commit_token();
            current == *token
        }

        fn today(&self, _plan: &TrainingPlanDto) -> NaiveDate {
            lock(&self.state).today
        }

        fn training_plan(
            &self,
            athlete_id: String,
        ) -> BoxFuture<'_, Result<TrainingPlanDto, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state.calls.push(format!("plan:{athlete_id}"));
            let result = if state.fail_plan {
                Err(CalendarSessionError::Read(
                    crate::athlete_reads::AthleteReadError::Mapping(
                        crate::MappingError::InvalidDate("private detail".to_string()),
                    ),
                ))
            } else {
                Ok(state.plan.clone())
            };
            Box::pin(ready(result))
        }

        fn owner_folders(
            &self,
        ) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state.calls.push("folders:owner".to_string());
            Box::pin(ready(Ok(state.folders.clone())))
        }

        fn preferences(
            &self,
            resources: ResourceSet,
        ) -> BoxFuture<'_, Result<AppPreferences, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state.calls.push("preferences".to_string());
            state.preference_scopes.push(resources);
            let result = state
                .preference_failure
                .map(|missing| Err(CalendarSessionError::Preferences { missing }))
                .unwrap_or_else(|| Ok(state.preferences.clone()));
            Box::pin(ready(result))
        }

        fn folder_workouts(
            &self,
            folder_id: i64,
        ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state.calls.push(format!("workouts:{folder_id}"));
            Box::pin(ready(Ok(state
                .workouts
                .get(&folder_id)
                .cloned()
                .unwrap_or_default())))
        }

        fn events(
            &self,
            athlete_id: String,
            oldest: NaiveDate,
            newest: NaiveDate,
        ) -> BoxFuture<'_, Result<Vec<CalendarEvent>, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state
                .calls
                .push(format!("events:{athlete_id}:{oldest}:{newest}"));
            state.event_windows.push((oldest, newest));
            Box::pin(ready(Ok(state.events.clone())))
        }

        fn activities(
            &self,
            athlete_id: String,
            oldest: NaiveDate,
            newest: NaiveDate,
        ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state
                .calls
                .push(format!("activities:{athlete_id}:{oldest}:{newest}"));
            state.activity_windows.push((oldest, newest));
            Box::pin(ready(Ok(state.activities.clone())))
        }

        fn with_intervals(
            &self,
            athlete_id: String,
            activities: Vec<RunActivity>,
            ids: BTreeSet<String>,
        ) -> BoxFuture<'_, Result<Vec<RunActivity>, CalendarSessionError>> {
            let mut state = lock(&self.state);
            state.calls.push(format!("details:{athlete_id}"));
            state.detail_ids.push(ids);
            let result = if state.fail_details {
                Err(CalendarSessionError::Closed)
            } else {
                Ok(activities)
            };
            Box::pin(ready(result))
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

    fn date(day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, day).unwrap()
    }

    fn base_state() -> FakeState {
        let event = CalendarEvent::new(
            100,
            CalendarEvent::WORKOUT,
            date(2),
            "Easy 8 km",
            Some(8),
            Some(80),
        );
        let activity = RunActivity {
            id: "run-1".to_string(),
            start_date_local: date(1).and_hms_opt(7, 0, 0).unwrap(),
            r#type: Some("Run".to_string()),
            distance_m: Some(8_000.0),
            moving_time_sec: Some(2_700),
            elapsed_time_sec: Some(2_800),
            race: false,
            paired_event_id: Some(100),
            intervals: Vec::new(),
            name: Some("Easy".to_string()),
            average_heartrate: Some(140.0),
            icu_training_load: None,
        };
        let folder = |id, start, name: &str| FolderSnapshot {
            id,
            name: name.to_string(),
            start_date: Some(start),
            description: None,
            athlete_id: Some("owner".to_string()),
            starting_ctl: None,
            starting_atl: None,
        };
        FakeState {
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            connected: vec!["owner".to_string(), "runner".to_string()],
            epoch: 0,
            generation: 1,
            today: date(3),
            plan: TrainingPlanDto {
                athlete_id: Some("runner".to_string()),
                training_plan_id: Some(8),
                training_plan_start_date: Some("2027-03-01".to_string()),
                timezone: Some("America/Chicago".to_string()),
                training_plan: None,
            },
            folders: vec![
                folder(7, date(3), "Wednesday folder"),
                folder(8, date(1), "Applied folder"),
            ],
            workouts: HashMap::from([(
                8,
                vec![PlanWorkout {
                    id: 80,
                    folder_id: 8,
                    day: 1,
                    name: "Easy 8 km".to_string(),
                    description: None,
                    doc: None,
                }],
            )]),
            events: vec![event],
            activities: vec![activity],
            preferences: AppPreferences::default(),
            preference_failure: None,
            fail_plan: false,
            fail_details: false,
            calls: Vec::new(),
            preference_scopes: Vec::new(),
            event_windows: Vec::new(),
            activity_windows: Vec::new(),
            detail_ids: Vec::new(),
        }
    }

    fn holder(source: &FakeCalendarSession) -> CalendarHolder {
        CalendarHolder::new(
            Arc::new(FakeCalendarSession {
                state: source.state(),
            }),
            Arc::new(SharedCalendarPlanReads),
        )
    }

    fn refresh(holder: &CalendarHolder) -> CalendarStateV1 {
        block_on(holder.refresh_calendar()).expect("calendar refresh");
        holder.snapshot()
    }

    fn plan_record(folder_id: i64, owner_id: &str, athlete_id: &str) -> PlanRecord {
        PlanRecord {
            folder_id,
            owner_id: owner_id.to_string(),
            athlete_id: athlete_id.to_string(),
            method: "DANIELS".to_string(),
            walks_counted: Some(false),
            ..Default::default()
        }
    }

    #[test]
    fn foreign_records_and_folders_cannot_supply_plan_details() {
        let source = FakeCalendarSession::new();
        {
            let mut state = lock(&source.state);
            state
                .preferences
                .plans
                .insert("8".to_string(), plan_record(8, "foreign-owner", "runner"));
            state
                .preferences
                .plans
                .insert("7".to_string(), plan_record(7, "owner", "foreign-athlete"));
        }
        let snapshot = refresh(&holder(&source));
        assert!(snapshot
            .folders
            .iter()
            .all(|folder| folder.method.is_none()));
        assert!(snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "PLAN_SETTINGS_UNKNOWN"));
    }

    #[test]
    fn the_picker_keeps_methods_from_the_owners_other_connected_athletes() {
        let source = FakeCalendarSession::new();
        lock(&source.state)
            .preferences
            .plans
            .insert("8".to_string(), plan_record(8, "owner", "owner"));
        let snapshot = refresh(&holder(&source));
        assert_eq!(
            Some("DANIELS"),
            snapshot
                .folders
                .iter()
                .find(|folder| folder.id == "8")
                .and_then(|folder| folder.method.as_deref())
        );
        assert!(snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "PLAN_SETTINGS_UNKNOWN"));
    }

    #[test]
    fn missing_browser_history_has_no_away_periods_and_unknown_plan_settings() {
        let source = FakeCalendarSession::new();
        lock(&source.state).preference_failure = Some(true);
        let snapshot = refresh(&holder(&source));
        assert!(snapshot
            .notices
            .iter()
            .all(|notice| notice.code != "PREFERENCES_UNREADABLE"));
        assert!(snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "PLAN_SETTINGS_UNKNOWN"));
        assert!(snapshot.error.is_none());
    }

    #[test]
    fn refresh_loads_folders_plan_and_month() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        let snapshot = refresh(&holder);
        assert_eq!(Some("2027-03-01"), snapshot.month.as_deref());
        assert_eq!(Some("8"), snapshot.applied_folder_id.as_deref());
        assert_eq!(Some("8"), snapshot.selected_folder_id.as_deref());
        assert_eq!(2, snapshot.folders.len());
        assert!(snapshot.error.is_none());
        assert!(!snapshot.weeks.is_empty());
        let calls = lock(&source.state).calls.clone();
        assert_eq!(Some("plan:runner"), calls.first().map(String::as_str),);
        assert!(calls.iter().any(|call| call == "folders:owner"));
        assert!(calls.iter().any(|call| call == "workouts:8"));
    }

    #[test]
    fn a_wednesday_start_folder_is_misaligned() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        block_on(holder.select_folder(CalendarSelectFolderRequestV1 {
            folder_id: Some("7".to_string()),
        }))
        .unwrap();
        let snapshot = holder.snapshot();
        assert!(!snapshot.aligned);
        assert!(snapshot
            .alignment_error
            .as_deref()
            .is_some_and(|error| error.contains("WEDNESDAY")));
    }

    #[test]
    fn unreadable_preferences_show_no_records_and_say_so() {
        let source = FakeCalendarSession::new();
        lock(&source.state).preference_failure = Some(false);
        let snapshot = refresh(&holder(&source));
        assert!(snapshot.error.is_none());
        assert!(snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "PREFERENCES_UNREADABLE"));
        assert!(!snapshot.weeks.is_empty());
    }

    #[test]
    fn the_records_read_are_scoped_to_every_owner_folder_used_by_the_picker() {
        let source = FakeCalendarSession::new();
        refresh(&holder(&source));
        let scopes = lock(&source.state).preference_scopes.clone();
        assert_eq!(1, scopes.len());
        assert_eq!(
            preference_read_resources_for_plans("runner", Some("owner"), [8, 7]),
            scopes[0]
        );
    }

    #[test]
    fn plan_settings_unknown_follows_the_selected_folder_record() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        assert!(refresh(&holder)
            .notices
            .iter()
            .any(|notice| notice.code == "PLAN_SETTINGS_UNKNOWN"));
        lock(&source.state)
            .preferences
            .plans
            .insert("8".to_string(), plan_record(8, "owner", "runner"));
        let snapshot = refresh(&holder);
        assert!(snapshot
            .notices
            .iter()
            .all(|notice| notice.code != "PLAN_SETTINGS_UNKNOWN"));
    }

    #[test]
    fn a_failed_read_leaves_the_error() {
        let source = FakeCalendarSession::new();
        lock(&source.state).fail_plan = true;
        let snapshot = refresh(&holder(&source));
        assert_eq!(
            Some("LOAD_FAILED"),
            snapshot.error.as_ref().map(|error| error.code.as_str())
        );
        assert!(snapshot
            .error
            .as_ref()
            .is_some_and(|error| !error.message.contains("private detail")));
        assert!(snapshot.weeks.is_empty());
    }

    #[test]
    fn refresh_follows_the_applied_plan_when_a_write_applied_another() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        {
            let mut state = lock(&source.state);
            state.plan.training_plan_id = Some(7);
            state.workouts.insert(7, Vec::new());
        }
        let snapshot = refresh(&holder);
        assert_eq!(Some("7"), snapshot.applied_folder_id.as_deref());
        assert_eq!(Some("7"), snapshot.selected_folder_id.as_deref());
    }

    #[test]
    fn an_explicit_folder_choice_survives_an_applied_plan_change() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        block_on(holder.select_folder(CalendarSelectFolderRequestV1 {
            folder_id: Some("8".to_string()),
        }))
        .unwrap();
        lock(&source.state).plan.training_plan_id = Some(7);
        let snapshot = refresh(&holder);
        assert_eq!(Some("7"), snapshot.applied_folder_id.as_deref());
        assert_eq!(Some("8"), snapshot.selected_folder_id.as_deref());
    }

    #[test]
    fn step_month_and_show_today_navigate() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        block_on(holder.show_month(CalendarShowMonthRequestV1 {
            month: "2027-04-01".to_string(),
        }))
        .unwrap();
        assert_eq!(Some("2027-04-01"), holder.snapshot().month.as_deref());
        block_on(holder.show_month(CalendarShowMonthRequestV1 {
            month: "2027-03-01".to_string(),
        }))
        .unwrap();
        assert_eq!(Some("2027-03-01"), holder.snapshot().month.as_deref());
    }

    #[test]
    fn month_reads_refresh_record_mappings_for_the_new_event_set() {
        let source = FakeCalendarSession::new();
        {
            let mut state = lock(&source.state);
            state.events[0].plan_workout_id = None;
            state
                .preferences
                .plans
                .insert("8".to_string(), plan_record(8, "owner", "runner"));
        }
        let holder = holder(&source);
        refresh(&holder);
        assert!(holder
            .snapshot()
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .all(|entry| entry.workout.is_none()));

        {
            let mut state = lock(&source.state);
            state.events[0].date = NaiveDate::from_ymd_opt(2027, 4, 2).unwrap();
            state.events[0].last_date = state.events[0].date;
            state
                .preferences
                .plans
                .get_mut("8")
                .unwrap()
                .moved_events
                .insert(
                    100,
                    MovedEventRecord {
                        workout_id: 80,
                        athlete_id: "runner".to_string(),
                    },
                );
        }
        block_on(holder.show_month(CalendarShowMonthRequestV1 {
            month: "2027-04-01".to_string(),
        }))
        .unwrap();
        assert!(holder
            .snapshot()
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .any(|entry| entry
                .workout
                .as_ref()
                .is_some_and(|workout| workout.id == "80")));
    }

    #[test]
    fn today_on_the_shown_month_does_not_read_again() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        let before = lock(&source.state).event_windows.len();
        block_on(holder.show_month(CalendarShowMonthRequestV1 {
            month: "2027-03-01".to_string(),
        }))
        .unwrap();
        assert_eq!(before, lock(&source.state).event_windows.len());
    }

    #[test]
    fn another_athlete_resets_the_calendar() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        let snapshot = refresh(&holder);
        let key = snapshot.weeks[0].days[1].entries[0].key.clone().unwrap();
        block_on(holder.select_entry(CalendarSelectEntryRequestV1 { key: Some(key) })).unwrap();
        assert!(holder.snapshot().selection.is_some());
        source.select("owner");
        refresh(&holder);
        let snapshot = holder.snapshot();
        assert_eq!(Some("owner"), snapshot.athlete_id.as_deref());
        assert!(snapshot.selection.is_none());
        assert_eq!(Some("2027-03-01"), snapshot.month.as_deref());
    }

    #[test]
    fn a_selection_change_masks_the_previous_athlete_before_refresh() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        source.select("owner");
        let snapshot = holder.snapshot();
        assert_eq!(Some("owner"), snapshot.athlete_id.as_deref());
        assert!(snapshot.weeks.is_empty());
        assert!(snapshot.selection.is_none());
        assert!(snapshot.default_selection.is_none());
        assert_eq!(Some("2027-03-01"), snapshot.month.as_deref());
    }

    #[test]
    fn a_month_change_resets_dismissed() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        block_on(holder.select_entry(CalendarSelectEntryRequestV1 { key: None })).unwrap();
        assert!(holder.snapshot().dismissed);
        block_on(holder.show_month(CalendarShowMonthRequestV1 {
            month: "2027-04-01".to_string(),
        }))
        .unwrap();
        assert!(!holder.snapshot().dismissed);
    }

    #[test]
    fn the_default_drawer_uses_an_ordinary_applied_workout() {
        let source = FakeCalendarSession::new();
        lock(&source.state).today = date(2);
        let snapshot = refresh(&holder(&source));
        assert!(snapshot
            .default_selection
            .as_ref()
            .is_some_and(|selection| matches!(
                selection,
                CalendarSelectionV1::Entry { entry } if entry.event.as_ref().is_some_and(|event| event.id == "100")
            )));
    }

    #[test]
    fn a_stale_opaque_selection_is_a_no_op() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        let before = holder.snapshot();
        block_on(holder.select_entry(CalendarSelectEntryRequestV1 {
            key: Some("event:999999".to_string()),
        }))
        .unwrap();
        let after = holder.snapshot();
        assert_eq!(before.revision, after.revision);
        assert_eq!(before.selection, after.selection);
    }

    #[test]
    fn month_reads_use_two_event_windows_and_pair_only_workout_details() {
        let source = FakeCalendarSession::new();
        refresh(&holder(&source));
        let state = lock(&source.state);
        assert_eq!(2, state.event_windows.len());
        assert!(state.event_windows[0].1 < state.event_windows[1].0);
        assert_eq!(
            state.activity_windows[0].1,
            date(3),
            "activities stop at athlete-local today"
        );
        assert_eq!(
            vec!["run-1".to_string()],
            state.detail_ids[0].iter().cloned().collect::<Vec<_>>()
        );
    }

    #[test]
    fn detail_failure_keeps_basic_calendar_and_reports_it() {
        let source = FakeCalendarSession::new();
        lock(&source.state).fail_details = true;
        let snapshot = refresh(&holder(&source));
        assert!(snapshot.error.is_none());
        assert!(snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "ACTIVITY_DETAILS_UNAVAILABLE"));
        assert!(snapshot
            .weeks
            .iter()
            .any(|week| week.days.iter().any(|day| !day.entries.is_empty())));
    }

    #[test]
    fn only_definitively_recorded_deletions_are_suppressed() {
        let source = FakeCalendarSession::new();
        {
            let mut state = lock(&source.state);
            let mut record = plan_record(8, "owner", "runner");
            record.deleted_workouts.insert(
                80,
                DeletedWorkoutRecord {
                    date: date(2),
                    athlete_id: "runner".to_string(),
                    event_id: 100,
                    state: runningcoach_data::preference_records::deletion_state::COMPLETE
                        .to_string(),
                    accepted: Vec::new(),
                },
            );
            state.preferences.plans.insert("8".to_string(), record);
        }
        let holder = holder(&source);
        let snapshot = refresh(&holder);
        assert!(snapshot
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .all(|entry| entry.event.as_ref().is_none_or(|event| event.id != "100")));
        {
            let mut state = lock(&source.state);
            state
                .preferences
                .plans
                .get_mut("8")
                .unwrap()
                .deleted_workouts
                .get_mut(&80)
                .unwrap()
                .state = runningcoach_data::preference_records::deletion_state::PENDING.to_string();
        }
        let snapshot = refresh(&holder);
        assert!(snapshot
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .any(|entry| entry.event.as_ref().is_some_and(|event| event.id == "100")));
    }

    #[test]
    fn selection_epoch_rejects_an_a_b_a_response() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        let old = holder.begin_refresh(None);
        source.select("owner");
        source.select("runner");
        assert!(!holder.commit_source(&old, |_| panic!("stale A→B→A must not commit")));
        holder.revision_or_closed(&old).unwrap();
        assert!(holder.snapshot().weeks.is_empty());
        assert!(!holder.snapshot().loading);
        assert_eq!(2, holder.session.selection_epoch());
    }

    #[test]
    fn month_request_generations_reject_an_a_b_a_navigation_response() {
        let source = FakeCalendarSession::new();
        let holder = holder(&source);
        refresh(&holder);
        let march = holder.begin_month(date(1));
        let _april = holder.begin_month(NaiveDate::from_ymd_opt(2027, 4, 1).unwrap());
        let latest_march = holder.begin_month(date(1));
        assert!(!holder.commit_source(&march, |_| panic!("older March request committed")));
        assert!(holder.commit_source(&latest_march, |_| {}));
    }
}
