//! Checked create/apply writes for generated plans, with an optional durable browser journal.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex, MutexGuard};

use chrono::{Duration, NaiveDate};
use runningcoach_data::dtos::{FolderCreateDto, WorkoutCreateDto};
use runningcoach_data::preference_records::{
    ManualRaceRecord, PlanRecord, SharedPlanDetailsBaseline,
};
use runningcoach_data::preferences_access::{PreferenceResources, SharedPreferencesTransform};
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::plan_verifier::PlanVerifier;
use runningcoach_domain::verification_report::VerificationReport;
use serde_json::Value;

use crate::folder_to_write::FolderToWrite;
use crate::plan_write_recovery::{PendingPlanWrite, PlanWriteRecovery, PLAN_WRITE_DETAIL_SCHEMA};
use crate::plan_write_session::{PlanSessionError, PlanWriteScope, SharedPlanWriteSession};
use crate::preference_read_resources::preference_read_resources;
use crate::replace_token::{CreateMode, ReplaceToken, ReplaceTokenBinding};
use crate::selected_athlete_session::SelectionCommitToken;
use crate::shared_plan_read::{self, SharedPlanReadScope};
use crate::verification_runner::VerificationRunner;
use crate::{dto_mapping, moved_events};

pub const PREFLIGHT_CALL: &str = "preflight";
pub const PREFERENCES_CALL: &str = "preferences";
pub const READ_BACK_CALL: &str = "read-back";
pub const PAST_DATES: &str = "plan contains dates before today";
pub const PENDING_WRITE: &str =
    "An earlier plan write for this athlete or folder name is unfinished; check it again or release it first. Nothing was sent.";
pub const PENDING_NOTICE: &str =
    "The write is kept: check intervals.icu, then check again to finish it or release it.";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReplaceInfo {
    pub current_plan_name: String,
    pub future_workout_event_count: usize,
    pub delete_from: Option<NaiveDate>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReplaceReview {
    pub info: ReplaceInfo,
    pub token: ReplaceToken,
}

#[derive(Clone, Debug, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum CreateResult {
    Success {
        folder_id: i64,
        workout_ids: Vec<i64>,
        applied: bool,
        report: VerificationReport,
        delete_failure: Option<String>,
        folder_name: String,
    },
    NeedsReplaceConfirmation(ReplaceReview),
    FolderExists {
        name: String,
    },
    Failure {
        failed_call: String,
        message: String,
        new_day: bool,
        pending_write_id: Option<String>,
    },
    Busy,
}

impl CreateResult {
    pub fn failure(call: impl Into<String>, message: impl Into<String>) -> Self {
        Self::Failure {
            failed_call: call.into(),
            message: message.into(),
            new_day: false,
            pending_write_id: None,
        }
    }

    pub fn pending(
        call: impl Into<String>,
        message: impl Into<String>,
        pending_write_id: Option<String>,
    ) -> Self {
        Self::Failure {
            failed_call: call.into(),
            message: message.into(),
            new_day: false,
            pending_write_id,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlanWriteError {
    InvalidFields(String),
    SetupRequired(String),
    Busy,
    NotOwned(String),
    StaleReview(String),
    ReadFailed(String),
    RefusedBeforeSend(String),
    Pending { id: String, stage: PlanWriteStep },
    VerificationFailed(String),
}

use crate::plan_write_recovery::PlanWriteStep;

impl std::fmt::Display for PlanWriteError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let message = match self {
            Self::InvalidFields(message)
            | Self::SetupRequired(message)
            | Self::NotOwned(message)
            | Self::StaleReview(message)
            | Self::ReadFailed(message)
            | Self::RefusedBeforeSend(message)
            | Self::VerificationFailed(message) => message.as_str(),
            Self::Busy => "Another write for this athlete is in progress.",
            Self::Pending { .. } => "The plan write is still pending.",
        };
        f.write_str(message)
    }
}

impl std::error::Error for PlanWriteError {}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlanAbandonResult {
    Abandoned(String),
    Failure(String),
    NotPending,
    Busy,
}

pub struct PlanWriter {
    session: SharedPlanWriteSession,
    verifier: Arc<VerificationRunner>,
    recovery: Option<Arc<dyn PlanWriteRecovery>>,
    folder_names: Mutex<BTreeSet<String>>,
}

impl PlanWriter {
    pub fn new(
        session: SharedPlanWriteSession,
        verifier: Arc<VerificationRunner>,
        recovery: Option<Arc<dyn PlanWriteRecovery>>,
    ) -> Self {
        Self {
            session,
            verifier,
            recovery,
            folder_names: Mutex::new(BTreeSet::new()),
        }
    }

    pub async fn review_replace(
        &self,
        scope: &PlanWriteScope,
        replacement_start_date: Option<NaiveDate>,
    ) -> Result<ReplaceReview, PlanWriteError> {
        scope
            .validate(self.session.as_ref())
            .map_err(|error| PlanWriteError::StaleReview(error.to_string()))?;
        let plan = self
            .session
            .training_plan(&scope.athlete_id)
            .await
            .map_err(read_error)?;
        let Some(plan_id) = plan.training_plan_id else {
            return Err(PlanWriteError::RefusedBeforeSend(
                "No plan is applied for this athlete.".to_string(),
            ));
        };
        self.replace_review(scope, &plan, plan_id, replacement_start_date)
            .await
            .map_err(read_error)
    }

    pub async fn create(
        &self,
        plan: &GeneratedPlan,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
        starting_fitness: Option<f64>,
        starting_fatigue: Option<f64>,
    ) -> Result<CreateResult, PlanWriteError> {
        scope
            .validate(self.session.as_ref())
            .map_err(|error| PlanWriteError::StaleReview(error.to_string()))?;
        let training_plan = self
            .session
            .training_plan(&scope.athlete_id)
            .await
            .map_err(read_error)?;
        let today = self
            .session
            .verification_today(&training_plan)
            .map_err(read_error)?;
        if !PlanVerifier::pre_write_generated(plan, today).passed() {
            return Err(PlanWriteError::VerificationFailed(
                "The generated plan failed its pre-write checks.".to_string(),
            ));
        }
        let folder = FolderToWrite::generated(
            plan,
            &scope.owner_id,
            &scope.athlete_id,
            starting_fitness,
            starting_fatigue,
        );
        self.write(folder, mode, scope, token).await
    }

    pub async fn write(
        &self,
        folder: FolderToWrite,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
    ) -> Result<CreateResult, PlanWriteError> {
        scope
            .validate(self.session.as_ref())
            .map_err(|error| PlanWriteError::StaleReview(error.to_string()))?;
        let Some(_permit) = self.session.writes().try_acquire(&scope.athlete_id) else {
            return Ok(CreateResult::Busy);
        };
        if let Err(error) = scope.validate(self.session.as_ref()) {
            return Ok(CreateResult::failure(PREFLIGHT_CALL, error.to_string()));
        }
        if !reserve_name(&self.folder_names, &folder.name) {
            return Ok(CreateResult::Busy);
        }
        let folder_name = folder.name.clone();
        let result = match &self.recovery {
            Some(recovery) => {
                self.write_recoverable(recovery.as_ref(), folder, mode, scope, token)
                    .await
            }
            None => self.write_direct(folder, mode, scope, token).await,
        };
        release_name(&self.folder_names, &folder_name);
        Ok(result)
    }

    pub async fn persist_draft_inputs(
        &self,
        scope: &PlanWriteScope,
        hard_effort_ids: BTreeSet<String>,
    ) -> Result<(), PlanWriteError> {
        scope
            .validate(self.session.as_ref())
            .map_err(|error| PlanWriteError::StaleReview(error.to_string()))?;
        let athlete_id = scope.athlete_id.clone();
        let resources = ResourceSet::new([PreferenceResources::athlete(&scope.athlete_id)]);
        self.session
            .preferences()
            .patch(
                &resources,
                Arc::new(move |mut preferences| {
                    let settings = preferences.settings(&athlete_id);
                    let mut athletes = preferences.athletes.clone();
                    let mut settings = settings;
                    settings.hard_effort_activity_ids = hard_effort_ids.iter().cloned().collect();
                    athletes.insert(athlete_id.clone(), settings);
                    preferences.athletes = athletes;
                    preferences
                }),
            )
            .await
            .map_err(|error| PlanWriteError::SetupRequired(error.to_string()))?;
        Ok(())
    }

    pub async fn persist_race_result(
        &self,
        scope: &PlanWriteScope,
        result: ManualRaceResult,
    ) -> Result<(), PlanWriteError> {
        scope
            .validate(self.session.as_ref())
            .map_err(|error| PlanWriteError::StaleReview(error.to_string()))?;
        if result.distance_m <= 0.0
            || !result.distance_m.is_finite()
            || result.time_sec <= 0.0
            || !result.time_sec.is_finite()
        {
            return Err(PlanWriteError::InvalidFields(
                "The manual race needs a positive finite distance and time.".to_string(),
            ));
        }
        let athlete_id = scope.athlete_id.clone();
        let record = ManualRaceRecord {
            date: result.date,
            distance_meters: result.distance_m,
            time_seconds: result.time_sec,
        };
        let resources = ResourceSet::new([PreferenceResources::athlete(&scope.athlete_id)]);
        self.session
            .preferences()
            .patch(
                &resources,
                Arc::new(move |mut preferences| {
                    let mut settings = preferences.settings(&athlete_id);
                    if !settings.manual_race_results.contains(&record) {
                        settings.manual_race_results.push(record.clone());
                    }
                    preferences.athletes.insert(athlete_id.clone(), settings);
                    preferences
                }),
            )
            .await
            .map_err(|error| PlanWriteError::SetupRequired(error.to_string()))?;
        Ok(())
    }

    pub async fn pending_writes(
        &self,
        athlete_id: Option<&str>,
    ) -> Result<Vec<PendingPlanWrite>, PlanWriteError> {
        let Some(recovery) = self.recovery.as_ref() else {
            return Ok(Vec::new());
        };
        recovery
            .pending()
            .await
            .map(|pending| {
                pending
                    .into_iter()
                    .filter(|item| athlete_id.is_none_or(|id| item.athlete_id == id))
                    .collect()
            })
            .map_err(|error| PlanWriteError::SetupRequired(error.to_string()))
    }

    pub async fn resume(
        &self,
        pending_id: &str,
        retry_unresolved: bool,
    ) -> Result<CreateResult, PlanWriteError> {
        self.resume_inner(pending_id, retry_unresolved, None).await
    }

    pub async fn resume_attested(
        &self,
        pending_id: &str,
        expected_step: PlanWriteStep,
        expected_fingerprint: &str,
    ) -> Result<CreateResult, PlanWriteError> {
        self.resume_inner(
            pending_id,
            true,
            Some((expected_step, expected_fingerprint)),
        )
        .await
    }

    async fn resume_inner(
        &self,
        pending_id: &str,
        retry_unresolved: bool,
        attestation: Option<(PlanWriteStep, &str)>,
    ) -> Result<CreateResult, PlanWriteError> {
        let Some(recovery) = self.recovery.as_ref() else {
            return Ok(CreateResult::failure(
                PREFLIGHT_CALL,
                "That plan write is no longer pending.",
            ));
        };
        let pending = recovery
            .pending()
            .await
            .map_err(|error| PlanWriteError::SetupRequired(error.to_string()))?
            .into_iter()
            .find(|pending| pending.id == pending_id)
            .ok_or_else(|| PlanWriteError::Pending {
                id: pending_id.to_string(),
                stage: PlanWriteStep::Verify,
            })?;
        if attestation.is_some_and(|(step, fingerprint)| {
            pending.step() != step
                || crate::plan_write_recovery::fingerprint(&pending) != fingerprint
                || !pending.progress.sent
        }) {
            return Ok(CreateResult::failure(
                PREFLIGHT_CALL,
                "The checked plan write changed; check it again before sending.",
            ));
        }
        let Some(_permit) = self.session.writes().try_acquire(&pending.athlete_id) else {
            return Ok(CreateResult::Busy);
        };
        if pending.never_sent() {
            let cleared = recovery.finish(&pending).await.unwrap_or(false);
            return Ok(if cleared {
                CreateResult::failure(
                    PREFLIGHT_CALL,
                    "The earlier plan write had sent nothing, so it was cleared; review the plan again.",
                )
            } else {
                CreateResult::pending(
                    PREFERENCES_CALL,
                    "Browser safety history could not clear the unsent write.",
                    Some(pending.id),
                )
            });
        }
        let resume_scope = PlanWriteScope {
            owner_id: pending.owner_id.clone(),
            athlete_id: pending.athlete_id.clone(),
            selection_epoch: pending.selection_epoch,
            draft_revision: pending.draft_revision,
        };
        if let Err(error) = resume_scope.validate(self.session.as_ref()) {
            return Ok(CreateResult::pending(
                PREFLIGHT_CALL,
                error.to_string(),
                Some(pending.id),
            ));
        }
        let reconciled = if pending.progress.sent {
            match self
                .reconcile_pending(recovery.as_ref(), &pending, retry_unresolved)
                .await
            {
                Reconciled::Adopted(next) => {
                    let Some(saved) = self.save_pending(recovery.as_ref(), &pending, next).await
                    else {
                        return Ok(CreateResult::pending(
                            PREFERENCES_CALL,
                            "The checked plan progress could not be saved.",
                            Some(pending.id),
                        ));
                    };
                    saved
                }
                Reconciled::Stop(result) => return Ok(result),
            }
        } else {
            pending
        };
        Ok(self
            .advance_recoverable(
                recovery.as_ref(),
                reconciled,
                Some(&resume_scope),
                retry_unresolved,
            )
            .await)
    }

    pub async fn abandon(&self, pending_id: &str) -> PlanAbandonResult {
        self.abandon_inner(pending_id, None).await
    }

    pub async fn abandon_attested(
        &self,
        pending_id: &str,
        expected_step: PlanWriteStep,
        expected_fingerprint: &str,
    ) -> PlanAbandonResult {
        self.abandon_inner(pending_id, Some((expected_step, expected_fingerprint)))
            .await
    }

    async fn abandon_inner(
        &self,
        pending_id: &str,
        attestation: Option<(PlanWriteStep, &str)>,
    ) -> PlanAbandonResult {
        let Some(recovery) = self.recovery.as_ref() else {
            return PlanAbandonResult::NotPending;
        };
        let pending = match recovery.pending().await {
            Ok(pending) => pending.into_iter().find(|pending| pending.id == pending_id),
            Err(error) => return PlanAbandonResult::Failure(error.to_string()),
        };
        let Some(pending) = pending else {
            return PlanAbandonResult::NotPending;
        };
        if attestation.is_some_and(|(step, fingerprint)| {
            pending.step() != step
                || crate::plan_write_recovery::fingerprint(&pending) != fingerprint
        }) {
            return PlanAbandonResult::Failure(
                "The checked plan write changed; check it again before releasing it.".to_string(),
            );
        }
        let Some(_permit) = self.session.writes().try_acquire(&pending.athlete_id) else {
            return PlanAbandonResult::Busy;
        };
        if let Some(folder_id) = pending.progress.folder_id {
            if pending.progress.folder_details_written
                && pending.progress.workout_ids.len() == pending.workouts.len()
                && pending.progress.to_remove.is_none()
            {
                let mut record = pending.record.clone();
                record.folder_id = folder_id;
                record.shared_details_baseline = Some(SharedPlanDetailsBaseline::from(&record));
                if let Err(error) = self.store_record(&record, Some(&pending)).await {
                    return PlanAbandonResult::Failure(format!(
                        "{error}; the plan write is still kept."
                    ));
                }
            }
        }
        match recovery.finish(&pending).await {
            Ok(true) => PlanAbandonResult::Abandoned(abandoned_message(&pending)),
            Ok(false) => PlanAbandonResult::Failure(
                "The pending plan changed; check it again before releasing it.".to_string(),
            ),
            Err(error) => PlanAbandonResult::Failure(error.to_string()),
        }
    }

    async fn write_direct(
        &self,
        folder: FolderToWrite,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
    ) -> CreateResult {
        let ready = match self.check_before_writes(&folder, mode, scope, token).await {
            Ok(ReadyCheck::Ready(value)) => value,
            Ok(ReadyCheck::Result(result)) => return result,
            Err(error) => {
                return CreateResult::failure(PREFLIGHT_CALL, error.to_string());
            }
        };
        let owner = &scope.owner_id;
        let call = format!("POST /athlete/{owner}/folders");
        let folder_body = FolderCreateDto {
            r#type: "PLAN".to_string(),
            name: folder.name.clone(),
            start_date_local: format!("{}T00:00:00", folder.folder_start),
            activity_types: vec!["Run".to_string()],
            workout_targets: vec!["PACE".to_string()],
            description: None,
            starting_ctl: folder.starting_ctl,
            starting_atl: folder.starting_atl,
        };
        let created = match self
            .session
            .client()
            .create_folder(owner, &folder_body)
            .await
        {
            Ok(created) => created,
            Err(error) => {
                return partial_failure(&call, None, &[], error);
            }
        };
        let folder_id = created.id;
        release_name(&self.folder_names, &folder.name);
        let mut record = folder.record(folder_id);
        record.shared_details_baseline = Some(SharedPlanDetailsBaseline::from(&record));
        let description = match self
            .write_folder_details(folder_id, &record, &scope.athlete_id)
            .await
        {
            Ok(description) => description,
            Err(error) => {
                return CreateResult::failure(
                    READ_BACK_CALL,
                    partial_message(folder_id, &[], error),
                )
            }
        };
        let mut workout_ids = Vec::new();
        for workout in folder
            .workouts
            .iter()
            .cloned()
            .sorted_by_key(|workout| workout.day)
        {
            let call = format!("POST /athlete/{owner}/workouts (day {})", workout.day);
            let body = WorkoutCreateDto {
                folder_id,
                r#type: "Run".to_string(),
                day: workout.day,
                name: workout.name,
                description: workout.description,
            };
            match self.session.client().create_workout(owner, &body).await {
                Ok(workout) => workout_ids.push(workout.id),
                Err(error) => return partial_failure(&call, Some(folder_id), &workout_ids, error),
            }
        }
        let applying = mode == CreateMode::CreateAndApply;
        if applying {
            let current = match self.session.training_plan(&scope.athlete_id).await {
                Ok(plan) => plan,
                Err(error) => {
                    return CreateResult::failure(
                        format!("GET /athlete/{}/training-plan", scope.athlete_id),
                        partial_message(folder_id, &workout_ids, error.to_string()),
                    )
                }
            };
            if current.training_plan_id != ready.applied_plan_id {
                return CreateResult::failure(
                    format!("PUT /athlete/{}/training-plan", scope.athlete_id),
                    partial_message(
                        folder_id,
                        &workout_ids,
                        "the applied plan changed; the apply was not sent",
                    ),
                );
            }
            if let Err(error) = self
                .session
                .client()
                .apply_training_plan(
                    &scope.athlete_id,
                    folder_id,
                    &folder.folder_start.to_string(),
                )
                .await
            {
                return partial_failure(
                    &format!("PUT /athlete/{}/training-plan", scope.athlete_id),
                    Some(folder_id),
                    &workout_ids,
                    error,
                );
            }
        }
        if let Err(error) = self.store_record(&record, None).await {
            let applied_notice = if applying {
                "; the plan was applied and old workouts were not deleted"
            } else {
                ""
            };
            return CreateResult::failure(
                PREFERENCES_CALL,
                format!(
                    "{}{} {}",
                    partial_message(folder_id, &workout_ids, error.to_string()),
                    applied_notice,
                    "The folder remains in intervals.icu."
                ),
            );
        }
        let delete_failure = if applying {
            self.delete_confirmed(scope, token, ready.applied_plan_id)
                .await
        } else {
            None
        };
        let report = match self
            .verifier
            .run(
                folder_id,
                folder.workouts.len(),
                Some(&folder.method),
                folder.race_date,
                runningcoach_domain::plan_verifier::VerificationScope::AfterCreate,
                &scope.athlete_id,
            )
            .await
        {
            Ok(report) if report.passed() => report,
            Ok(report) => {
                return CreateResult::failure(
                    "verification",
                    format!(
                        "{} {}",
                        partial_message(
                            folder_id,
                            &workout_ids,
                            format!(
                                "verification failed: {}",
                                report
                                    .failing()
                                    .iter()
                                    .map(|item| item.name.as_str())
                                    .collect::<Vec<_>>()
                                    .join(", ")
                            )
                        ),
                        "Check the created plan before continuing."
                    ),
                )
            }
            Err(error) => {
                return CreateResult::failure(
                    "verification",
                    partial_message(folder_id, &workout_ids, error.to_string()),
                )
            }
        };
        if let Err(error) = self
            .verify_folder_description(folder_id, &description)
            .await
        {
            return CreateResult::failure(
                READ_BACK_CALL,
                partial_message(folder_id, &workout_ids, error),
            );
        }
        CreateResult::Success {
            folder_id,
            workout_ids,
            applied: applying,
            report,
            delete_failure,
            folder_name: folder.name,
        }
    }

    async fn write_recoverable(
        &self,
        recovery: &dyn PlanWriteRecovery,
        folder: FolderToWrite,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
    ) -> CreateResult {
        let pending = match recovery.pending().await {
            Ok(existing) => existing,
            Err(error) => {
                return CreateResult::failure(PREFLIGHT_CALL, error.to_string());
            }
        };
        for stale in pending.iter().filter(|pending| pending.never_sent()) {
            let _ = recovery.finish(stale).await;
        }
        if pending.iter().any(|pending| {
            !pending.never_sent()
                && (pending.athlete_id == scope.athlete_id || pending.folder_name == folder.name)
        }) {
            return CreateResult::failure(PREFLIGHT_CALL, PENDING_WRITE);
        }
        let Some(mut draft) = self.pending_draft(&folder, mode, scope, token) else {
            return CreateResult::failure(
                PREFLIGHT_CALL,
                "This plan cannot be represented safely for browser recovery; nothing was sent.",
            );
        };
        let begun = match recovery.begin(&draft).await {
            Ok(Some(pending)) => pending,
            Ok(None) => return CreateResult::failure(PREFLIGHT_CALL, PENDING_WRITE),
            Err(error) => return CreateResult::failure(PREFLIGHT_CALL, error.to_string()),
        };
        let checked = self.check_before_writes(&folder, mode, scope, token).await;
        if let Ok(ReadyCheck::Ready(_)) = checked {
            draft = begun.clone();
            draft.progress.sent = false;
            match recovery.update(&begun, &draft).await {
                Ok(Some(saved)) => {
                    let result = self
                        .advance_recoverable(recovery, saved, Some(scope), false)
                        .await;
                    release_name(&self.folder_names, &folder.name);
                    return result;
                }
                Ok(None) => {
                    return CreateResult::pending(
                        PREFERENCES_CALL,
                        "Browser safety history changed; nothing was sent.",
                        Some(begun.id),
                    )
                }
                Err(error) => {
                    return CreateResult::pending(
                        PREFERENCES_CALL,
                        error.to_string(),
                        Some(begun.id),
                    )
                }
            }
        }
        let _ = recovery.finish(&begun).await;
        match checked {
            Ok(ReadyCheck::Result(result)) => result,
            Ok(ReadyCheck::Ready(_)) => unreachable!("ready handled above"),
            Err(error) => CreateResult::failure(PREFLIGHT_CALL, error.to_string()),
        }
    }

    async fn advance_recoverable(
        &self,
        recovery: &dyn PlanWriteRecovery,
        mut pending: PendingPlanWrite,
        scope: Option<&PlanWriteScope>,
        retry: bool,
    ) -> CreateResult {
        let _ = retry;
        let token = scope.map(|scope| SelectionCommitToken {
            athlete_id: scope.athlete_id.clone(),
            epoch: scope.selection_epoch,
        });
        loop {
            if token
                .as_ref()
                .is_some_and(|token| !self.session.is_selection_current(token))
            {
                return CreateResult::pending(
                    PREFLIGHT_CALL,
                    "This plan belongs to another athlete selection; no further requests were sent.",
                    Some(pending.id.clone()),
                );
            }
            match pending.step() {
                PlanWriteStep::Folder => {
                    pending = match self.mark_sent(recovery, &pending).await {
                        Some(pending) => pending,
                        None => {
                            return CreateResult::failure(
                                PREFERENCES_CALL,
                                "Browser safety history could not record the folder request.",
                            )
                        }
                    };
                    let body = FolderCreateDto {
                        r#type: "PLAN".to_string(),
                        name: pending.folder_name.clone(),
                        start_date_local: format!("{}T00:00:00", pending.folder_start),
                        activity_types: vec!["Run".to_string()],
                        workout_targets: vec!["PACE".to_string()],
                        description: None,
                        starting_ctl: pending.starting_ctl,
                        starting_atl: pending.starting_atl,
                    };
                    let result = self
                        .run_guarded(
                            recovery,
                            &pending,
                            Box::pin(async {
                                match self
                                    .session
                                    .client()
                                    .create_folder(&pending.owner_id, &body)
                                    .await
                                {
                                    Ok(folder) => CreateResult::Success {
                                        folder_id: folder.id,
                                        workout_ids: Vec::new(),
                                        applied: false,
                                        report: VerificationReport::default(),
                                        delete_failure: None,
                                        folder_name: pending.folder_name.clone(),
                                    },
                                    Err(error) => CreateResult::pending(
                                        format!("POST /athlete/{}/folders", pending.owner_id),
                                        format!("may have taken effect ({error})"),
                                        Some(pending.id.clone()),
                                    ),
                                }
                            }),
                        )
                        .await;
                    match result {
                        CreateResult::Success { folder_id, .. } => {
                            let mut next = pending.clone();
                            next.progress.folder_id = Some(folder_id);
                            next.progress.sent = false;
                            pending = match self.save_pending(recovery, &pending, next).await {
                                Some(saved) => saved,
                                None => {
                                    return CreateResult::pending(
                                        PREFERENCES_CALL,
                                        "The folder checkpoint was not saved; no workout request was sent.",
                                        Some(pending.id),
                                    )
                                }
                            };
                        }
                        result => return result,
                    }
                }
                PlanWriteStep::FolderDetails => {
                    let folder_id = pending.progress.folder_id.expect("folder id");
                    let document = match self
                        .session
                        .client()
                        .get_folder_documents(&pending.owner_id)
                        .await
                    {
                        Ok(documents) => documents
                            .into_iter()
                            .find(|document| document["id"].as_i64() == Some(folder_id)),
                        Err(error) => {
                            return CreateResult::pending(
                                format!("GET /athlete/{}/folders", pending.owner_id),
                                error.to_string(),
                                Some(pending.id.clone()),
                            )
                        }
                    };
                    let Some(mut document) = document else {
                        return CreateResult::pending(
                            READ_BACK_CALL,
                            "The created folder is not listed.",
                            Some(pending.id.clone()),
                        );
                    };
                    let mut record = pending.record.clone();
                    record.folder_id = folder_id;
                    record.shared_details_baseline = Some(SharedPlanDetailsBaseline::from(&record));
                    let existing = document["description"].as_str().map(str::to_string);
                    let description = match self.shared_description(
                        &record,
                        &pending.athlete_id,
                        folder_id,
                        &document,
                        existing.as_deref(),
                    ) {
                        Ok(description) => description,
                        Err(error) => {
                            return CreateResult::pending(
                                READ_BACK_CALL,
                                error,
                                Some(pending.id.clone()),
                            )
                        }
                    };
                    document["description"] = Value::String(description.clone());
                    pending =
                        match self.mark_sent(recovery, &pending).await {
                            Some(next) => next,
                            None => return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The folder-details checkpoint was not saved; no update was sent.",
                                Some(pending.id.clone()),
                            ),
                        };
                    let result = self
                        .run_guarded(
                            recovery,
                            &pending,
                            Box::pin(async {
                                match self
                                    .session
                                    .client()
                                    .update_folder_document(&pending.owner_id, folder_id, &document)
                                    .await
                                {
                                    Ok(_) => CreateResult::Success {
                                        folder_id,
                                        workout_ids: Vec::new(),
                                        applied: false,
                                        report: VerificationReport::default(),
                                        delete_failure: None,
                                        folder_name: pending.folder_name.clone(),
                                    },
                                    Err(error) => CreateResult::pending(
                                        format!(
                                            "PUT /athlete/{}/folders/{folder_id}",
                                            pending.owner_id
                                        ),
                                        format!("may have taken effect ({error})"),
                                        Some(pending.id.clone()),
                                    ),
                                }
                            }),
                        )
                        .await;
                    if !matches!(result, CreateResult::Success { .. }) {
                        return result;
                    }
                    if let Err(error) = self
                        .verify_folder_description(folder_id, &description)
                        .await
                    {
                        return CreateResult::pending(
                            READ_BACK_CALL,
                            error,
                            Some(pending.id.clone()),
                        );
                    }
                    let mut next = pending.clone();
                    next.progress.folder_details_written = true;
                    next.progress.sent = false;
                    pending = match self.save_pending(recovery, &pending, next).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The folder-details checkpoint was not saved.",
                                Some(pending.id),
                            )
                        }
                    };
                }
                PlanWriteStep::Workout => {
                    let index = pending.progress.workout_ids.len();
                    let workout = pending.workouts[index].clone();
                    pending = match self.mark_sent(recovery, &pending).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The workout checkpoint was not saved.",
                                Some(pending.id.clone()),
                            )
                        }
                    };
                    let body = WorkoutCreateDto {
                        folder_id: pending.progress.folder_id.expect("folder id"),
                        r#type: "Run".to_string(),
                        day: workout.day,
                        name: workout.name,
                        description: workout.description,
                    };
                    let result = self
                        .run_guarded(
                            recovery,
                            &pending,
                            Box::pin(async {
                                match self
                                    .session
                                    .client()
                                    .create_workout(&pending.owner_id, &body)
                                    .await
                                {
                                    Ok(workout) => CreateResult::Success {
                                        folder_id: body.folder_id,
                                        workout_ids: vec![workout.id],
                                        applied: false,
                                        report: VerificationReport::default(),
                                        delete_failure: None,
                                        folder_name: pending.folder_name.clone(),
                                    },
                                    Err(error) => CreateResult::pending(
                                        format!(
                                            "POST /athlete/{}/workouts (day {})",
                                            pending.owner_id, body.day
                                        ),
                                        format!("may have taken effect ({error})"),
                                        Some(pending.id.clone()),
                                    ),
                                }
                            }),
                        )
                        .await;
                    let CreateResult::Success { workout_ids, .. } = result else {
                        return result;
                    };
                    let mut next = pending.clone();
                    next.progress
                        .workout_ids
                        .push(workout_ids.into_iter().next().expect("one workout id"));
                    next.progress.sent = false;
                    pending = match self.save_pending(recovery, &pending, next).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The workout checkpoint was not saved.",
                                Some(pending.id),
                            )
                        }
                    };
                }
                PlanWriteStep::Apply => {
                    let call = format!("PUT /athlete/{}/training-plan", pending.athlete_id);
                    let plan = match self.session.training_plan(&pending.athlete_id).await {
                        Ok(plan) => plan,
                        Err(error) => {
                            return CreateResult::pending(
                                format!("GET /athlete/{}/training-plan", pending.athlete_id),
                                error.to_string(),
                                Some(pending.id),
                            )
                        }
                    };
                    if plan.training_plan_id == pending.progress.folder_id {
                        let mut next = pending.clone();
                        next.progress.applied = true;
                        next.progress.sent = false;
                        pending = match self.save_pending(recovery, &pending, next).await {
                            Some(saved) => saved,
                            None => {
                                return CreateResult::pending(
                                    PREFERENCES_CALL,
                                    "The adopted apply checkpoint was not saved.",
                                    Some(pending.id),
                                )
                            }
                        };
                        continue;
                    }
                    if plan.training_plan_id != pending.confirmed_plan {
                        return CreateResult::pending(
                            call,
                            "the applied plan changed; the apply was not sent",
                            Some(pending.id),
                        );
                    }
                    pending = match self.mark_sent(recovery, &pending).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The apply checkpoint was not saved.",
                                Some(pending.id.clone()),
                            )
                        }
                    };
                    let result = self
                        .run_guarded(
                            recovery,
                            &pending,
                            Box::pin(async {
                                match self
                                    .session
                                    .client()
                                    .apply_training_plan(
                                        &pending.athlete_id,
                                        pending.progress.folder_id.expect("folder id"),
                                        &pending.folder_start.to_string(),
                                    )
                                    .await
                                {
                                    Ok(_) => CreateResult::Success {
                                        folder_id: pending.progress.folder_id.expect("folder id"),
                                        workout_ids: pending.progress.workout_ids.clone(),
                                        applied: true,
                                        report: VerificationReport::default(),
                                        delete_failure: None,
                                        folder_name: pending.folder_name.clone(),
                                    },
                                    Err(error) => CreateResult::pending(
                                        call.clone(),
                                        format!("may have taken effect ({error})"),
                                        Some(pending.id.clone()),
                                    ),
                                }
                            }),
                        )
                        .await;
                    if !matches!(result, CreateResult::Success { .. }) {
                        return result;
                    }
                    let mut next = pending.clone();
                    next.progress.applied = true;
                    next.progress.sent = false;
                    pending =
                        match self.save_pending(recovery, &pending, next).await {
                            Some(saved) => saved,
                            None => return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The apply checkpoint was not saved; no later request was sent.",
                                Some(pending.id),
                            ),
                        };
                }
                PlanWriteStep::Record => {
                    let resources = ResourceSet::new([PreferenceResources::plan(
                        &pending.progress.folder_id.expect("folder id").to_string(),
                    )]);
                    let mut record = pending.record.clone();
                    record.folder_id = pending.progress.folder_id.expect("folder id");
                    record.shared_details_baseline = Some(SharedPlanDetailsBaseline::from(&record));
                    let transform_record = record.clone();
                    let transform: SharedPreferencesTransform = Arc::new(move |mut preferences| {
                        preferences.plans.insert(
                            transform_record.folder_id.to_string(),
                            transform_record.clone(),
                        );
                        preferences
                    });
                    match recovery
                        .update_preferences(&pending, &resources, transform)
                        .await
                    {
                        Ok(_) => {}
                        Err(error) => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                error.to_string(),
                                Some(pending.id),
                            )
                        }
                    }
                    let (to_remove, remove_from, notice) =
                        match self.recoverable_removals(recovery, &pending).await {
                            Ok(value) => value,
                            Err(error) => {
                                return CreateResult::pending(
                                    "GET /athlete/events",
                                    error.to_string(),
                                    Some(pending.id),
                                )
                            }
                        };
                    let mut next = pending.clone();
                    next.progress.to_remove = Some(to_remove);
                    next.progress.remove_from = remove_from;
                    next.progress.kept_notice = notice;
                    pending = match self.save_pending(recovery, &pending, next).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The plan record checkpoint was not saved.",
                                Some(pending.id),
                            )
                        }
                    };
                }
                PlanWriteStep::Remove => {
                    let Some(id) = pending.progress.to_remove.as_ref().and_then(|to_remove| {
                        to_remove
                            .iter()
                            .find(|id| !pending.progress.removed.contains(id))
                            .copied()
                    }) else {
                        continue;
                    };
                    pending = match self.mark_sent(recovery, &pending).await {
                        Some(next) => next,
                        None => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The remove checkpoint was not saved.",
                                Some(pending.id.clone()),
                            )
                        }
                    };
                    let result = self
                        .run_guarded(
                            recovery,
                            &pending,
                            Box::pin(async {
                                match self
                                    .session
                                    .client()
                                    .delete_event(&pending.athlete_id, id)
                                    .await
                                {
                                    Ok(()) => CreateResult::Success {
                                        folder_id: pending.progress.folder_id.expect("folder id"),
                                        workout_ids: pending.progress.workout_ids.clone(),
                                        applied: pending.progress.applied,
                                        report: VerificationReport::default(),
                                        delete_failure: None,
                                        folder_name: pending.folder_name.clone(),
                                    },
                                    Err(error) => CreateResult::pending(
                                        format!(
                                            "DELETE /athlete/{}/events/{id}",
                                            pending.athlete_id
                                        ),
                                        format!("may have taken effect ({error})"),
                                        Some(pending.id.clone()),
                                    ),
                                }
                            }),
                        )
                        .await;
                    if !matches!(result, CreateResult::Success { .. }) {
                        return result;
                    }
                    let mut next = pending.clone();
                    next.progress.removed.push(id);
                    next.progress.sent = false;
                    pending =
                        match self.save_pending(recovery, &pending, next).await {
                            Some(saved) => saved,
                            None => return CreateResult::pending(
                                PREFERENCES_CALL,
                                "The remove checkpoint was not saved; no later request was sent.",
                                Some(pending.id),
                            ),
                        };
                }
                PlanWriteStep::Verify => {
                    let resources = preference_read_resources(
                        &pending.athlete_id,
                        Some(&pending.owner_id),
                        pending.progress.folder_id,
                    );
                    let preferences = match recovery.load_preferences(&pending, &resources).await {
                        Ok(preferences) => preferences,
                        Err(error) => {
                            return CreateResult::pending(
                                PREFERENCES_CALL,
                                error.to_string(),
                                Some(pending.id),
                            )
                        }
                    };
                    let report = match self
                        .verifier
                        .run_with_preferences(
                            pending.progress.folder_id.expect("folder id"),
                            pending.workouts.len(),
                            Some(&method_for_name(&pending.method)),
                            pending.race_date,
                            runningcoach_domain::plan_verifier::VerificationScope::AfterCreate,
                            &pending.athlete_id,
                            &preferences,
                        )
                        .await
                    {
                        Ok(report) => report,
                        Err(error) => {
                            return CreateResult::pending(
                                "verification",
                                error.to_string(),
                                Some(pending.id),
                            )
                        }
                    };
                    if !report.passed() {
                        return CreateResult::pending(
                            "verification",
                            "The written plan failed verification.",
                            Some(pending.id),
                        );
                    }
                    if !recovery.finish(&pending).await.unwrap_or(false) {
                        return CreateResult::pending(
                            PREFERENCES_CALL,
                            "The verified plan could not be cleared from safety history.",
                            Some(pending.id),
                        );
                    }
                    let delete_failure = pending.removal_notice();
                    return CreateResult::Success {
                        folder_id: pending.progress.folder_id.expect("folder id"),
                        workout_ids: pending.progress.workout_ids,
                        applied: pending.apply,
                        report,
                        delete_failure,
                        folder_name: pending.folder_name,
                    };
                }
            }
        }
    }

    async fn reconcile_pending(
        &self,
        recovery: &dyn PlanWriteRecovery,
        pending: &PendingPlanWrite,
        retry: bool,
    ) -> Reconciled {
        let again = retry.then(|| {
            let mut next = pending.clone();
            next.progress.sent = false;
            next
        });
        let result: Result<Reconciled, PlanSessionError> = async {
            match pending.step() {
                PlanWriteStep::Folder => {
                    let folders = self.session.owner_folders().await?;
                    let matching = folders
                        .into_iter()
                        .filter(|folder| {
                            folder.name == pending.folder_name
                                && folder.start_date == Some(pending.folder_start)
                        })
                        .collect::<Vec<_>>();
                    let plan = self.session.training_plan(&pending.athlete_id).await?;
                    let preferences = recovery
                        .load_preferences(
                            pending,
                            &preference_read_resources(
                                &pending.athlete_id,
                                Some(&pending.owner_id),
                                None,
                            ),
                        )
                        .await
                        .map_err(|error| PlanSessionError::read(error.to_string()))?;
                    let mut candidates = Vec::new();
                    for folder in matching {
                        let workouts = self.session.folder_workouts(folder.id).await?;
                        candidates.push(crate::plan_write_matching::FolderCandidate {
                            id: folder.id,
                            workout_count: workouts.len(),
                            applied: plan.training_plan_id == Some(folder.id),
                            recorded: preferences.plans.contains_key(&folder.id.to_string()),
                        });
                    }
                    match crate::plan_write_matching::SafePlanWriteMatching::folder(
                        pending,
                        &candidates,
                    ) {
                        crate::plan_write_matching::PlanWriteMatch::Found(folder_id) => {
                            let mut next = pending.clone();
                            next.progress.folder_id = Some(folder_id);
                            next.progress.sent = false;
                            Ok(Reconciled::Adopted(next))
                        }
                        crate::plan_write_matching::PlanWriteMatch::Missing => Ok(again
                            .map(Reconciled::Adopted)
                            .unwrap_or_else(|| {
                                Reconciled::Stop(CreateResult::pending(
                                    format!("POST /athlete/{}/folders", pending.owner_id),
                                    "was not found in intervals.icu, but may still arrive",
                                    Some(pending.id.clone()),
                                ))
                            })),
                        crate::plan_write_matching::PlanWriteMatch::Unclear(reason) => {
                            Ok(Reconciled::Stop(CreateResult::pending(
                                READ_BACK_CALL,
                                format!("can't be checked: {reason}"),
                                Some(pending.id.clone()),
                            )))
                        }
                    }
                }
                PlanWriteStep::FolderDetails => {
                    let folder_id = pending.progress.folder_id.expect("folder id");
                    let mut expected_record = pending.record.clone();
                    expected_record.folder_id = folder_id;
                    let exact = self
                        .session
                        .owner_folders()
                        .await?
                        .into_iter()
                        .find(|folder| folder.id == folder_id)
                        .is_some_and(|folder| {
                            matches!(
                                shared_plan_read::read(SharedPlanReadScope {
                                    owner_id: pending.owner_id.clone(),
                                    athlete_id: pending.athlete_id.clone(),
                                    folder,
                                    applied_folder_id: None,
                                    local_record: Some(expected_record.clone()),
                                }),
                                shared_plan_read::SharedPlanRead::Found(found)
                                    if found.shared.as_ref().is_some_and(|shared| {
                                        shared
                                            == &runningcoach_data::plan_details_block::SharedPlanDetails::from_record(
                                                &expected_record,
                                            )
                                    })
                            )
                        });
                    if exact {
                        let mut next = pending.clone();
                        next.progress.folder_details_written = true;
                        next.progress.sent = false;
                        Ok(Reconciled::Adopted(next))
                    } else {
                        Ok(again.map(Reconciled::Adopted).unwrap_or_else(|| {
                            Reconciled::Stop(CreateResult::pending(
                                READ_BACK_CALL,
                                "the folder details were not found, but the request may still arrive",
                                Some(pending.id.clone()),
                            ))
                        }))
                    }
                }
                PlanWriteStep::Workout => {
                    let folder_id = pending.progress.folder_id.expect("folder id");
                    let listed = self.session.folder_workouts(folder_id).await?;
                    if !pending
                        .progress
                        .workout_ids
                        .iter()
                        .all(|id| listed.iter().any(|workout| workout.id == *id))
                    {
                        return Ok(Reconciled::Stop(CreateResult::pending(
                            READ_BACK_CALL,
                            format!("folder {folder_id} changed"),
                            Some(pending.id.clone()),
                        )));
                    }
                    let extra = listed
                        .into_iter()
                        .filter(|workout| !pending.progress.workout_ids.contains(&workout.id))
                        .collect::<Vec<_>>();
                    match crate::plan_write_matching::SafePlanWriteMatching::workout(
                        pending,
                        &extra,
                    ) {
                        crate::plan_write_matching::PlanWriteMatch::Found(workout_id) => {
                            let mut next = pending.clone();
                            next.progress.workout_ids.push(workout_id);
                            next.progress.sent = false;
                            Ok(Reconciled::Adopted(next))
                        }
                        crate::plan_write_matching::PlanWriteMatch::Missing => Ok(again
                            .map(Reconciled::Adopted)
                            .unwrap_or_else(|| {
                                Reconciled::Stop(CreateResult::pending(
                                    "POST workout",
                                    "was not found in intervals.icu, but may still arrive",
                                    Some(pending.id.clone()),
                                ))
                            })),
                        crate::plan_write_matching::PlanWriteMatch::Unclear(reason) => {
                            Ok(Reconciled::Stop(CreateResult::pending(
                                READ_BACK_CALL,
                                format!("can't be checked: {reason}"),
                                Some(pending.id.clone()),
                            )))
                        }
                    }
                }
                PlanWriteStep::Apply => {
                    let plan = self.session.training_plan(&pending.athlete_id).await?;
                    if plan.training_plan_id == pending.progress.folder_id {
                        let mut next = pending.clone();
                        next.progress.applied = true;
                        next.progress.sent = false;
                        Ok(Reconciled::Adopted(next))
                    } else {
                        Ok(again.map(Reconciled::Adopted).unwrap_or_else(|| {
                            Reconciled::Stop(CreateResult::pending(
                                format!(
                                    "PUT /athlete/{}/training-plan",
                                    pending.athlete_id
                                ),
                                "was not found in intervals.icu, but may still arrive",
                                Some(pending.id.clone()),
                            ))
                        }))
                    }
                }
                PlanWriteStep::Remove => {
                    let event_id = pending
                        .progress
                        .to_remove
                        .as_ref()
                        .and_then(|to_remove| {
                            to_remove
                                .iter()
                                .find(|id| !pending.progress.removed.contains(id))
                                .copied()
                        })
                        .expect("remove step has an unresolved id");
                    let events = self
                        .session
                        .future_events(
                            pending.progress.remove_from.unwrap_or(NaiveDate::MIN),
                            &pending.athlete_id,
                        )
                        .await?;
                    if events.iter().all(|event| event.id != event_id) {
                        let mut next = pending.clone();
                        next.progress.removed.push(event_id);
                        next.progress.sent = false;
                        Ok(Reconciled::Adopted(next))
                    } else if retry {
                        let (eligible, _, _) =
                            self.recoverable_removals(recovery, pending).await?;
                        if !eligible.contains(&event_id) {
                            Ok(Reconciled::Stop(CreateResult::pending(
                                format!("remove event {event_id}"),
                                "was not sent again: its day passed, it was run, or the athlete time zone is unknown; the first request may still arrive",
                                Some(pending.id.clone()),
                            )))
                        } else {
                            Ok(Reconciled::Adopted(again.expect("retry clone")))
                        }
                    } else {
                        Ok(Reconciled::Stop(CreateResult::pending(
                            format!("remove event {event_id}"),
                            "was still present in intervals.icu, but the first request may arrive",
                            Some(pending.id.clone()),
                        )))
                    }
                }
                PlanWriteStep::Record | PlanWriteStep::Verify => {
                    let mut next = pending.clone();
                    next.progress.sent = false;
                    Ok(Reconciled::Adopted(next))
                }
            }
        }
        .await;
        result.unwrap_or_else(|error| {
            Reconciled::Stop(CreateResult::pending(
                READ_BACK_CALL,
                format!("failed, so the last request cannot be checked ({error})"),
                Some(pending.id.clone()),
            ))
        })
    }

    async fn check_before_writes(
        &self,
        folder: &FolderToWrite,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
    ) -> Result<ReadyCheck, PlanSessionError> {
        scope.validate(self.session.as_ref())?;
        for workout in &folder.workouts {
            if folder.folder_start + Duration::days(workout.day as i64) != workout.date {
                return Ok(ReadyCheck::Result(CreateResult::failure(
                    PREFLIGHT_CALL,
                    format!(
                        "workout days do not match their dates from folder Monday {}",
                        folder.folder_start
                    ),
                )));
            }
        }
        if self
            .session
            .owner_folders()
            .await?
            .iter()
            .any(|existing| existing.name == folder.name)
        {
            return Ok(ReadyCheck::Result(CreateResult::FolderExists {
                name: folder.name.clone(),
            }));
        }
        let plan = self.session.training_plan(&scope.athlete_id).await?;
        let today = self.session.verification_today(&plan)?;
        if folder.start_date < today || folder.workouts.iter().any(|workout| workout.date < today) {
            return Ok(ReadyCheck::Result(CreateResult::failure(
                PREFLIGHT_CALL,
                PAST_DATES,
            )));
        }
        let applying = mode == CreateMode::CreateAndApply;
        let applied = plan.training_plan_id;
        if applying {
            if let Some(applied_plan_id) = applied {
                let Some(token) = token else {
                    return Ok(ReadyCheck::Result(CreateResult::NeedsReplaceConfirmation(
                        self.replace_review(scope, &plan, applied_plan_id, Some(folder.start_date))
                            .await?,
                    )));
                };
                if !token.matches_binding(
                    &scope.owner_id,
                    &scope.athlete_id,
                    scope.selection_epoch,
                    scope.draft_revision,
                ) || applied != Some(token.plan_id())
                {
                    return Ok(ReadyCheck::Result(CreateResult::NeedsReplaceConfirmation(
                        self.replace_review(scope, &plan, applied_plan_id, Some(folder.start_date))
                            .await?,
                    )));
                }
                let fresh = self
                    .replace_review(
                        scope,
                        &plan,
                        applied_plan_id,
                        token.replacement_start_date(),
                    )
                    .await?;
                if fresh.token.event_ids() != token.event_ids()
                    || fresh.token.replacement_start_date() != token.replacement_start_date()
                {
                    return Ok(ReadyCheck::Result(CreateResult::NeedsReplaceConfirmation(
                        fresh,
                    )));
                }
            }
        }
        Ok(ReadyCheck::Ready(Ready {
            applied_plan_id: applied,
        }))
    }

    async fn replace_review(
        &self,
        scope: &PlanWriteScope,
        plan: &runningcoach_data::dtos::TrainingPlanDto,
        plan_id: i64,
        replacement_start_date: Option<NaiveDate>,
    ) -> Result<ReplaceReview, PlanSessionError> {
        let Some(today) = self.session.athlete_today(plan) else {
            return Ok(ReplaceReview {
                info: ReplaceInfo {
                    current_plan_name: plan
                        .training_plan
                        .as_ref()
                        .map(|folder| folder.name.clone())
                        .unwrap_or_else(|| format!("plan {plan_id}")),
                    future_workout_event_count: 0,
                    delete_from: None,
                },
                token: ReplaceToken::bound(
                    plan_id,
                    &BTreeSet::new(),
                    &BTreeMap::new(),
                    replacement_start_date,
                    binding(scope),
                ),
            });
        };
        let replaced = self
            .replaced_workouts(&scope.athlete_id, plan_id, today, replacement_start_date)
            .await?;
        let event_ids = replaced
            .events
            .iter()
            .map(|event| event.id)
            .collect::<BTreeSet<_>>();
        let event_dates = replaced
            .events
            .iter()
            .map(|event| (event.id, event.date))
            .collect::<BTreeMap<_, _>>();
        Ok(ReplaceReview {
            info: ReplaceInfo {
                current_plan_name: plan
                    .training_plan
                    .as_ref()
                    .map(|folder| folder.name.clone())
                    .unwrap_or_else(|| format!("plan {plan_id}")),
                future_workout_event_count: event_ids.len(),
                delete_from: Some(replaced.from),
            },
            token: ReplaceToken::bound(
                plan_id,
                &event_ids,
                &event_dates,
                replacement_start_date,
                binding(scope),
            ),
        })
    }

    async fn replaced_workouts(
        &self,
        athlete_id: &str,
        plan_id: i64,
        today: NaiveDate,
        replacement_start_date: Option<NaiveDate>,
    ) -> Result<Replaced, PlanSessionError> {
        let future = self.session.future_events(today, athlete_id).await?;
        let resources =
            preference_read_resources(athlete_id, Some(self.session.owner_id()), Some(plan_id));
        let preferences = self
            .session
            .preferences()
            .read(&resources)
            .await
            .map_err(|error| PlanSessionError::read(error.to_string()))?;
        let mapped = moved_events::of(
            preferences.plans.get(&plan_id.to_string()),
            Some(plan_id),
            self.session.owner_id(),
            athlete_id,
            &future,
        );
        let events = future
            .into_iter()
            .filter(|event| {
                event.category == CalendarEvent::WORKOUT
                    && (event.plan_folder_id == Some(plan_id) || mapped.contains_key(&event.id))
                    && event.date >= today
            })
            .collect::<Vec<_>>();
        let replacement_week_start = replacement_start_date.map_or(today, monday_on_or_before);
        let first_changeable =
            if replacement_week_start <= today && events.iter().any(|event| event.date == today) {
                self.session.first_changeable_day(today, athlete_id).await?
            } else {
                today
            };
        let from = first_changeable.max(replacement_week_start);
        Ok(Replaced {
            from,
            events: events
                .into_iter()
                .filter(|event| event.date >= from)
                .collect(),
        })
    }

    async fn delete_confirmed(
        &self,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
        applied: Option<i64>,
    ) -> Option<String> {
        let (Some(token), Some(plan_id)) = (token, applied) else {
            return None;
        };
        let announced = token.event_ids();
        if announced.is_empty() {
            return None;
        }
        let plan = self.session.training_plan(&scope.athlete_id).await.ok()?;
        let Some(today) = self.session.athlete_today(&plan) else {
            return Some(
                "Old workouts weren't deleted because the athlete's time zone is unknown; remove them in intervals.icu.".to_string(),
            );
        };
        let fresh = match self
            .replaced_workouts(
                &scope.athlete_id,
                plan_id,
                today,
                token.replacement_start_date(),
            )
            .await
        {
            Ok(replaced) => replaced.events,
            Err(error) => {
                return Some(format!(
                    "{} Safety history could not be read: {error}",
                    not_deleted(announced.len(), announced.len())
                ))
            }
        };
        let doomed = fresh
            .into_iter()
            .filter(|event| announced.contains(&event.id))
            .map(|event| event.id)
            .collect::<Vec<_>>();
        for (index, event_id) in doomed.iter().enumerate() {
            if self
                .session
                .client()
                .delete_event(&scope.athlete_id, *event_id)
                .await
                .is_err()
            {
                return Some(not_deleted(doomed.len() - index, doomed.len()));
            }
        }
        None
    }

    async fn write_folder_details(
        &self,
        folder_id: i64,
        record: &PlanRecord,
        athlete_id: &str,
    ) -> Result<String, String> {
        let mut document = self
            .session
            .client()
            .get_folder_documents(self.session.owner_id())
            .await
            .map_err(|error| error.to_string())?
            .into_iter()
            .find(|document| document["id"].as_i64() == Some(folder_id))
            .ok_or_else(|| format!("folder {folder_id} is not listed"))?;
        let existing = document["description"].as_str().map(str::to_string);
        let description = self.shared_description(
            record,
            athlete_id,
            folder_id,
            &document,
            existing.as_deref(),
        )?;
        document["description"] = Value::String(description.clone());
        self.session
            .client()
            .update_folder_document(self.session.owner_id(), folder_id, &document)
            .await
            .map_err(|error| error.to_string())?;
        self.verify_folder_description(folder_id, &description)
            .await?;
        Ok(description)
    }

    fn shared_description(
        &self,
        record: &PlanRecord,
        athlete_id: &str,
        folder_id: i64,
        document: &Value,
        existing: Option<&str>,
    ) -> Result<String, String> {
        let folder: runningcoach_data::dtos::FolderDto =
            serde_json::from_value(document.clone())
                .map_err(|_| "The created folder document could not be read safely.".to_string())?;
        let folder = dto_mapping::folder(&folder)
            .map_err(|error| format!("The created folder could not be mapped: {error}"))?;
        shared_plan_read::rewrite_description(
            &SharedPlanReadScope {
                owner_id: self.session.owner_id().to_string(),
                athlete_id: athlete_id.to_string(),
                folder: FolderSnapshot {
                    id: folder_id,
                    ..folder
                },
                applied_folder_id: None,
                local_record: Some(record.clone()),
            },
            record,
            existing,
        )
    }

    async fn verify_folder_description(
        &self,
        folder_id: i64,
        description: &str,
    ) -> Result<(), String> {
        let found = self
            .session
            .owner_folders()
            .await
            .map_err(|error| error.to_string())?
            .into_iter()
            .find(|folder| folder.id == folder_id);
        let Some(found) = found else {
            return Err(format!("folder {folder_id} is not listed"));
        };
        if found.description.as_deref() != Some(description) {
            return Err(format!(
                "folder {folder_id} plan details did not read back as sent"
            ));
        }
        Ok(())
    }

    async fn store_record(
        &self,
        record: &PlanRecord,
        pending: Option<&PendingPlanWrite>,
    ) -> Result<(), String> {
        let resources =
            ResourceSet::new([PreferenceResources::plan(&record.folder_id.to_string())]);
        let record = record.clone();
        let transform: SharedPreferencesTransform = Arc::new(move |mut preferences| {
            preferences
                .plans
                .insert(record.folder_id.to_string(), record.clone());
            preferences
        });
        match (pending, self.recovery.as_ref()) {
            (Some(pending), Some(recovery)) => recovery
                .update_preferences(pending, &resources, transform)
                .await
                .map(|_| ())
                .map_err(|error| error.to_string()),
            _ => self
                .session
                .preferences()
                .patch(&resources, transform)
                .await
                .map(|_| ())
                .map_err(|error| error.to_string()),
        }
    }

    fn pending_draft(
        &self,
        folder: &FolderToWrite,
        mode: CreateMode,
        scope: &PlanWriteScope,
        token: Option<&ReplaceToken>,
    ) -> Option<PendingPlanWrite> {
        let template = folder.record(1);
        let next = folder.record(2);
        let mut template_next = template.clone();
        template_next.folder_id = 2;
        if next != template_next {
            return None;
        }
        let applying = mode == CreateMode::CreateAndApply;
        Some(PendingPlanWrite {
            schema_version: PLAN_WRITE_DETAIL_SCHEMA,
            id: format!(
                "plan-{}-{}-{}",
                scope.athlete_id, scope.selection_epoch, scope.draft_revision
            ),
            owner_id: scope.owner_id.clone(),
            athlete_id: scope.athlete_id.clone(),
            selection_epoch: scope.selection_epoch,
            draft_revision: scope.draft_revision,
            folder_name: folder.name.clone(),
            folder_start: folder.folder_start,
            start_date: folder.start_date,
            apply: applying,
            method: method_name(&folder.method).to_string(),
            race_date: folder.race_date,
            confirmed_plan: token.map(ReplaceToken::plan_id).filter(|_| applying),
            confirmed_events: token
                .map(|token| token.event_ids().into_iter().collect())
                .unwrap_or_default(),
            confirmed_event_dates: token.map(ReplaceToken::event_dates).unwrap_or_default(),
            replacement_start_date: token.and_then(ReplaceToken::replacement_start_date),
            workouts: folder
                .workouts
                .iter()
                .cloned()
                .sorted_by_key(|workout| workout.day)
                .map(|workout| crate::plan_write_recovery::PendingPlanWorkout {
                    day: workout.day,
                    date: workout.date,
                    name: workout.name,
                    description: workout.description,
                })
                .collect(),
            record: template,
            starting_ctl: folder.starting_ctl,
            starting_atl: folder.starting_atl,
            progress: Default::default(),
        })
    }

    async fn recoverable_removals(
        &self,
        recovery: &dyn PlanWriteRecovery,
        pending: &PendingPlanWrite,
    ) -> Result<(Vec<i64>, Option<NaiveDate>, Option<String>), PlanSessionError> {
        let Some(applied) = pending.confirmed_plan.filter(|_| pending.apply) else {
            return Ok((Vec::new(), None, None));
        };
        let plan = self.session.training_plan(&pending.athlete_id).await?;
        let Some(today) = self.session.athlete_today(&plan) else {
            return Ok((
                Vec::new(),
                None,
                Some(
                    "Old workouts weren't deleted because the athlete's time zone is unknown; remove them in intervals.icu.".to_string(),
                ),
            ));
        };
        if pending.confirmed_events.is_empty() {
            return Ok((Vec::new(), Some(today), None));
        }
        let future = self
            .session
            .future_events(today, &pending.athlete_id)
            .await?;
        let replacement_week_start = pending
            .replacement_start_date
            .map_or(today, monday_on_or_before);
        let first_changeable =
            if replacement_week_start <= today && future.iter().any(|event| event.date == today) {
                self.session
                    .first_changeable_day(today, &pending.athlete_id)
                    .await?
            } else {
                today
            };
        let from = first_changeable.max(replacement_week_start);
        let resources =
            preference_read_resources(&pending.athlete_id, Some(&pending.owner_id), Some(applied));
        let preferences = recovery
            .load_preferences(pending, &resources)
            .await
            .map_err(|error| PlanSessionError::read(error.to_string()))?;
        let mapped = moved_events::of(
            preferences.plans.get(&applied.to_string()),
            Some(applied),
            &pending.owner_id,
            &pending.athlete_id,
            &future,
        );
        let eligible = future
            .into_iter()
            .filter(|event| {
                event.category == CalendarEvent::WORKOUT
                    && event.date >= from
                    && (event.plan_folder_id == Some(applied) || mapped.contains_key(&event.id))
                    && pending.confirmed_events.contains(&event.id)
                    && pending
                        .confirmed_event_dates
                        .get(&event.id)
                        .is_some_and(|reviewed_date| reviewed_date == &event.date)
            })
            .map(|event| event.id)
            .collect();
        Ok((eligible, Some(from), None))
    }

    async fn mark_sent(
        &self,
        recovery: &dyn PlanWriteRecovery,
        pending: &PendingPlanWrite,
    ) -> Option<PendingPlanWrite> {
        let mut next = pending.clone();
        next.progress.sent = true;
        self.save_pending(recovery, pending, next).await
    }

    async fn save_pending(
        &self,
        recovery: &dyn PlanWriteRecovery,
        previous: &PendingPlanWrite,
        next: PendingPlanWrite,
    ) -> Option<PendingPlanWrite> {
        if previous == &next {
            return Some(next);
        }
        recovery.update(previous, &next).await.ok().flatten()
    }

    async fn run_guarded(
        &self,
        recovery: &dyn PlanWriteRecovery,
        pending: &PendingPlanWrite,
        work: runningcoach_data::maybe_send::BoxFuture<'_, CreateResult>,
    ) -> CreateResult {
        match recovery.with_pending(pending, work).await {
            Ok(result) => result,
            Err(error) => CreateResult::pending(
                PREFERENCES_CALL,
                error.to_string(),
                Some(pending.id.clone()),
            ),
        }
    }
}

enum ReadyCheck {
    Ready(Ready),
    Result(CreateResult),
}

#[allow(clippy::large_enum_variant)]
enum Reconciled {
    Adopted(PendingPlanWrite),
    Stop(CreateResult),
}

struct Ready {
    applied_plan_id: Option<i64>,
}

struct Replaced {
    from: NaiveDate,
    events: Vec<CalendarEvent>,
}

fn binding(scope: &PlanWriteScope) -> ReplaceTokenBinding {
    ReplaceTokenBinding {
        owner_id: scope.owner_id.clone(),
        athlete_id: scope.athlete_id.clone(),
        selection_epoch: scope.selection_epoch,
        draft_revision: scope.draft_revision,
    }
}

fn read_error(error: PlanSessionError) -> PlanWriteError {
    if error.stale {
        PlanWriteError::StaleReview(error.to_string())
    } else {
        PlanWriteError::ReadFailed(error.to_string())
    }
}

fn reserve_name(names: &Mutex<BTreeSet<String>>, name: &str) -> bool {
    lock(names).insert(name.to_string())
}

fn release_name(names: &Mutex<BTreeSet<String>>, name: &str) {
    lock(names).remove(name);
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn method_name(method: &runningcoach_domain::training_method::TrainingMethod) -> &'static str {
    match method.id() {
        runningcoach_domain::training_method::MethodId::Daniels => "DANIELS",
        runningcoach_domain::training_method::MethodId::Singles => "SINGLES",
    }
}

fn method_for_name(name: &str) -> runningcoach_domain::training_method::TrainingMethod {
    runningcoach_domain::training_method::method_for(match name {
        "SINGLES" => runningcoach_domain::training_method::MethodId::Singles,
        _ => runningcoach_domain::training_method::MethodId::Daniels,
    })
}

fn partial_failure(
    call: &str,
    folder_id: Option<i64>,
    workout_ids: &[i64],
    error: runningcoach_data::intervals_api_exception::IntervalsApiException,
) -> CreateResult {
    let uncertain = error.write_outcome_uncertain;
    let maybe = if uncertain {
        format!("{call} may have taken effect; check intervals.icu. ")
    } else {
        String::new()
    };
    CreateResult::failure(
        call,
        format!(
            "{call} failed ({error}). {}{maybe}",
            partial_created(folder_id, workout_ids)
        ),
    )
}

fn partial_created(folder_id: Option<i64>, workout_ids: &[i64]) -> String {
    match (folder_id, workout_ids) {
        (None, _) => "Nothing was created.".to_string(),
        (Some(folder), []) => {
            format!("Created folder {folder}. The partial folder remains in intervals.icu.")
        }
        (Some(folder), ids) => format!(
            "Created folder {folder} and workouts {}. The partial folder remains in intervals.icu.",
            ids.iter()
                .map(i64::to_string)
                .collect::<Vec<_>>()
                .join(", ")
        ),
    }
}

fn partial_message(folder_id: i64, workout_ids: &[i64], reason: impl std::fmt::Display) -> String {
    format!(
        "{reason}. {}",
        partial_created(Some(folder_id), workout_ids)
    )
}

fn not_deleted(left: usize, total: usize) -> String {
    format!("{left} of {total} old workouts couldn't be deleted; remove them in intervals.icu.")
}

fn abandoned_message(pending: &PendingPlanWrite) -> String {
    let late = if pending.progress.sent {
        " Its last request may still take effect or arrive."
    } else {
        ""
    };
    let created = match pending.progress.folder_id {
        None => "Nothing was created.".to_string(),
        Some(folder_id) if pending.progress.workout_ids.is_empty() => {
            format!("Created folder {folder_id}.")
        }
        Some(folder_id) => format!(
            "Created folder {folder_id} and workouts {}.",
            pending
                .progress
                .workout_ids
                .iter()
                .map(i64::to_string)
                .collect::<Vec<_>>()
                .join(", ")
        ),
    };
    let left = pending
        .progress
        .to_remove
        .as_ref()
        .map(|to_remove| {
            to_remove
                .iter()
                .filter(|id| !pending.progress.removed.contains(id))
                .count()
        })
        .unwrap_or_else(|| {
            if pending.progress.applied {
                pending.confirmed_events.len()
            } else {
                0
            }
        });
    let old = if left > 0 {
        format!(" Up to {left} old workouts may remain; remove them in intervals.icu.")
    } else {
        String::new()
    };
    format!("The plan write was released. {created}{late}{old}")
}

trait SortedByKey<T> {
    fn sorted_by_key<K: Ord>(self, key: impl FnMut(&T) -> K) -> std::vec::IntoIter<T>;
}

impl<T: Clone, I: IntoIterator<Item = T>> SortedByKey<T> for I {
    fn sorted_by_key<K: Ord>(self, mut key: impl FnMut(&T) -> K) -> std::vec::IntoIter<T> {
        let mut items = self.into_iter().collect::<Vec<_>>();
        items.sort_by_key(|item| key(item));
        items.into_iter()
    }
}
