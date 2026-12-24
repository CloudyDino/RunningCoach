//! Live, read-only verification shared by PlanWriter and later Accept flows.

use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::preference_records::PlanRecord;
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::plan_verifier::{
    AppliedPlanRef, PlanVerifier, VerificationInput, VerificationScope,
};
use runningcoach_domain::run_spike_guard;
use runningcoach_domain::training_method::TrainingMethod;
use runningcoach_domain::verification_report::{
    CheckNames, CheckResult, CheckStatus, VerificationReport,
};

use crate::plan_record_analysis;
use crate::plan_write_session::{PlanSessionError, VerificationSession};
use crate::preference_read_resources::preference_read_resources;

pub type SharedVerificationSession = Arc<dyn VerificationSession>;

pub struct VerificationRunner {
    session: SharedVerificationSession,
}

impl VerificationRunner {
    pub fn new(session: SharedVerificationSession) -> Self {
        Self { session }
    }

    pub async fn run(
        &self,
        folder_id: i64,
        expected_workout_count: usize,
        method: Option<&TrainingMethod>,
        race_date: Option<NaiveDate>,
        scope: VerificationScope,
        athlete_id: &str,
    ) -> Result<VerificationReport, PlanSessionError> {
        let resources =
            preference_read_resources(athlete_id, Some(self.session.owner_id()), Some(folder_id));
        let preferences = self.read_preferences(resources).await?;
        self.run_with_preferences(
            folder_id,
            expected_workout_count,
            method,
            race_date,
            scope,
            athlete_id,
            &preferences,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn run_with_preferences(
        &self,
        folder_id: i64,
        expected_workout_count: usize,
        method: Option<&TrainingMethod>,
        race_date: Option<NaiveDate>,
        scope: VerificationScope,
        athlete_id: &str,
        preferences: &runningcoach_data::preference_records::AppPreferences,
    ) -> Result<VerificationReport, PlanSessionError> {
        let folder = self
            .session
            .owner_folders()
            .await?
            .into_iter()
            .find(|folder| folder.id == folder_id);
        let Some(folder) = folder else {
            return Ok(folder_not_found(folder_id));
        };
        let workouts = self.session.folder_workouts(folder_id).await?;
        let plan = self.session.training_plan(athlete_id).await?;
        let today = self.session.verification_today(&plan)?;
        let applied = AppliedPlanRef {
            training_plan_id: plan.training_plan_id,
            start_date: plan
                .training_plan_start_date
                .as_deref()
                .and_then(|date| date.parse().ok()),
        };
        let future_events = if applied.training_plan_id == Some(folder_id) {
            Some(self.session.future_events(today, athlete_id).await?)
        } else {
            None
        };
        let record = preferences.plans.get(&folder_id.to_string());
        Ok(PlanVerifier::verify(&VerificationInput {
            folder,
            workouts,
            expected_workout_count: expected_workout_count as i32,
            method: method.cloned(),
            applied_plan: Some(applied),
            requested_start_date: record.and_then(|record| record.requested_start_date),
            race_date,
            future_events: future_events.clone(),
            today,
            scope,
            bands: None,
            external: record.is_none_or(PlanRecord::external),
            intent: record
                .filter(|record| !record.external())
                .map(crate::dto_mapping::plan_intent)
                .transpose()
                .map_err(|error| PlanSessionError::read(error.to_string()))?
                .unwrap_or_default(),
            moved_workout_ids: record
                .map(|record| record.moved_workouts.keys().copied().collect())
                .unwrap_or_default(),
            moved_events: record
                .map(|record| {
                    record.moved_events_of(
                        athlete_id,
                        &future_events
                            .as_deref()
                            .unwrap_or_default()
                            .iter()
                            .map(|event| event.id)
                            .collect::<Vec<_>>(),
                    )
                })
                .map(|events| events.into_iter().collect())
                .unwrap_or_default(),
            accepted_deviations: record
                .map(crate::dto_mapping::accepted_deviations)
                .unwrap_or_default(),
            distance_unit: plan_record_analysis::plan_unit(record),
            walks_counted: plan_record_analysis::walks_counted_in(record),
            deleted_workout_ids: record
                .map(|record| record.recorded_deletions().into_iter().collect())
                .unwrap_or_default(),
            run_history: run_history(record, method),
        }))
    }

    async fn read_preferences(
        &self,
        resources: ResourceSet,
    ) -> Result<runningcoach_data::preference_records::AppPreferences, PlanSessionError> {
        self.session
            .preferences()
            .read(&resources)
            .await
            .map_err(|error| PlanSessionError::read(error.to_string()))
    }
}

fn run_history(
    record: Option<&PlanRecord>,
    method: Option<&TrainingMethod>,
) -> Vec<runningcoach_domain::run_spike_guard::RunVolume> {
    let basis = record
        .and_then(|record| record.basis.as_ref())
        .map(crate::dto_mapping::progression_basis)
        .map(|basis| basis.recent_runs)
        .unwrap_or_default();
    let Some(method) = method else {
        return basis;
    };
    let intent = record
        .filter(|record| !record.external())
        .and_then(|record| crate::dto_mapping::plan_intent(record).ok())
        .unwrap_or_default();
    run_spike_guard::with_post_race(&basis, &intent, method.volume_unit())
}

fn folder_not_found(folder_id: i64) -> VerificationReport {
    let detail = format!("folder {folder_id} not found");
    let skipped = [
        CheckNames::START_ALIGNMENT,
        CheckNames::ID_ORDER,
        CheckNames::TITLE,
        CheckNames::DURATION,
        CheckNames::PACE_TARGET,
        CheckNames::LONG_RUN,
        CheckNames::RUN_SPIKES,
        CheckNames::RACE_DATE,
        CheckNames::CALENDAR,
    ]
    .into_iter()
    .map(|name| CheckResult {
        name: name.to_string(),
        status: CheckStatus::Skipped,
        detail: detail.clone(),
    });
    VerificationReport::new(
        std::iter::once(CheckResult {
            name: CheckNames::WORKOUT_COUNT.to_string(),
            status: CheckStatus::Fail,
            detail: detail.clone(),
        })
        .chain(skipped)
        .collect(),
    )
}
