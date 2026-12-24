//! Browser journal and recovery bindings for checked Plan writes.

use std::rc::Rc;

use runningcoach_app::plan_write_recovery::{
    decode_pending, fingerprint, pending_intent, recovery_step_name, PendingPlanWrite,
    PlanRecoveryError, PlanWriteRecovery, PlanWriteStep, PLAN_WRITE_OPERATION,
};
use runningcoach_app::plan_writer::{CreateResult, PlanAbandonResult, PlanWriter};
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::SharedPreferencesTransform;
use runningcoach_data::reservation::{Resource, ResourceSet};

use crate::browser_store::{BrowserOwnerStore, BrowserStoreError};
use crate::session::{
    CommandErrorV1, RecoveryActionV1, RecoveryAttestationV1, RecoveryChallengeV1, RecoveryHandler,
    RecoveryPortFailure, RecoveryRouter,
};

fn recovery_error(error: BrowserStoreError) -> PlanRecoveryError {
    PlanRecoveryError::new(error.to_string())
}

impl PlanWriteRecovery for BrowserOwnerStore {
    fn pending(&self) -> BoxFuture<'_, Result<Vec<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            let intents = self
                .pending(&ResourceSet::new([Resource::Exclusive]))
                .await
                .map_err(recovery_error)?;
            intents
                .into_iter()
                .filter(|intent| intent.operation == PLAN_WRITE_OPERATION)
                .map(|intent| decode_pending(&intent))
                .collect()
        })
    }

    fn begin<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            self.begin(&intent).await.map_err(recovery_error)?;
            Ok(Some(pending.clone()))
        })
    }

    fn update<'a>(
        &'a self,
        previous: &'a PendingPlanWrite,
        next: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            let previous_intent = pending_intent(previous)?;
            let mut current = previous_intent.clone();
            if previous.resources() != next.resources() {
                let mut expanded = previous_intent.clone();
                expanded.resources = next.resources();
                current = self
                    .expand(&previous_intent, &expanded)
                    .await
                    .map_err(recovery_error)?;
            }
            let advanced = self
                .advance(
                    &current,
                    serde_json::to_value(&next.progress)
                        .map_err(|error| PlanRecoveryError::new(error.to_string()))?,
                )
                .await
                .map_err(recovery_error)?;
            let decoded = decode_pending(&advanced)?;
            Ok((decoded == *next).then_some(decoded))
        })
    }

    fn finish<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<bool, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            self.finish(&intent).await.map_err(recovery_error)?;
            Ok(true)
        })
    }

    fn with_pending<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        work: BoxFuture<'a, CreateResult>,
    ) -> BoxFuture<'a, Result<CreateResult, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            self.with_pending(&intent.resources, &intent, move |_| {
                Box::pin(async move { Ok(work.await) })
            })
            .await
            .map_err(recovery_error)
        })
    }

    fn load_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        _resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            self.with_pending(&intent.resources, &intent, |context| {
                Box::pin(async move { context.load().await })
            })
            .await
            .map_err(recovery_error)
        })
    }

    fn update_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        _resources: &'a ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            self.with_pending(&intent.resources, &intent, move |context| {
                Box::pin(async move { context.update(transform).await })
            })
            .await
            .map_err(recovery_error)
        })
    }
}

pub struct BrowserPlanRecovery {
    writer: Rc<PlanWriter>,
}

impl BrowserPlanRecovery {
    pub fn new(writer: Rc<PlanWriter>) -> Self {
        Self { writer }
    }

    pub fn register(self, router: &RecoveryRouter) -> Result<(), CommandErrorV1> {
        router.register_handler(PLAN_WRITE_OPERATION, Rc::new(self))
    }
}

impl RecoveryHandler for BrowserPlanRecovery {
    fn recover<'a>(
        &'a self,
        intent: &'a PendingIntent,
        action: RecoveryActionV1,
        attestation: Option<RecoveryAttestationV1>,
    ) -> BoxFuture<'a, Result<Option<RecoveryChallengeV1>, RecoveryPortFailure>> {
        Box::pin(async move {
            let pending = decode_pending(intent).map_err(|_| RecoveryPortFailure::failed())?;
            match action {
                RecoveryActionV1::Check => {
                    let result = self
                        .writer
                        .resume(&pending.id, false)
                        .await
                        .map_err(|_| RecoveryPortFailure::failed())?;
                    match result {
                        CreateResult::Busy => Err(RecoveryPortFailure::failed()),
                        CreateResult::Failure { .. } => {
                            let remaining = self
                                .writer
                                .pending_writes(None)
                                .await
                                .map_err(|_| RecoveryPortFailure::failed())?
                                .into_iter()
                                .find(|item| item.id == pending.id)
                                .ok_or_else(RecoveryPortFailure::failed)?;
                            Ok(Some(plan_challenge(&remaining)))
                        }
                        _ => Ok(None),
                    }
                }
                RecoveryActionV1::SendAgain => {
                    let Some((step, fingerprint)) = confirmed_challenge(&pending, attestation)
                    else {
                        return Err(RecoveryPortFailure::failed());
                    };
                    if !pending.progress.sent {
                        return Err(RecoveryPortFailure::failed());
                    }
                    let result = self
                        .writer
                        .resume_attested(&pending.id, step, &fingerprint)
                        .await
                        .map_err(|_| RecoveryPortFailure::failed())?;
                    match result {
                        CreateResult::Success { .. } => Ok(None),
                        _ => Err(RecoveryPortFailure::failed()),
                    }
                }
                RecoveryActionV1::Release => {
                    let Some((step, fingerprint)) = confirmed_challenge(&pending, attestation)
                    else {
                        return Err(RecoveryPortFailure::failed());
                    };
                    match self
                        .writer
                        .abandon_attested(&pending.id, step, &fingerprint)
                        .await
                    {
                        PlanAbandonResult::Abandoned(_) => Ok(None),
                        _ => Err(RecoveryPortFailure::failed()),
                    }
                }
            }
        })
    }
}

fn plan_challenge(pending: &PendingPlanWrite) -> RecoveryChallengeV1 {
    RecoveryChallengeV1 {
        step: recovery_step_name(pending.step()).to_string(),
        fingerprint: fingerprint(pending),
        warning: format!(
            "The {} request may already have landed. Check intervals.icu before continuing or releasing this plan write.",
            recovery_step_name(pending.step())
        ),
    }
}

fn confirmed_challenge(
    pending: &PendingPlanWrite,
    attestation: Option<RecoveryAttestationV1>,
) -> Option<(PlanWriteStep, String)> {
    let attestation = attestation?;
    let challenge = attestation.challenge?;
    if !attestation.confirmed || challenge != plan_challenge(pending) {
        return None;
    }
    Some((pending.step(), challenge.fingerprint))
}

#[cfg(all(test, target_arch = "wasm32", feature = "browser-tests"))]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use chrono::NaiveDate;
    use runningcoach_app::plan_write_recovery::{
        PendingPlanProgress, PendingPlanWorkout, PendingPlanWrite, PLAN_WRITE_DETAIL_SCHEMA,
    };
    use runningcoach_data::commissioning::CommissioningEvidence;
    use runningcoach_data::preference_records::PlanRecord;
    use wasm_bindgen_test::wasm_bindgen_test;

    use super::*;

    static NEXT: AtomicU64 = AtomicU64::new(1);

    fn pending(owner: &str) -> PendingPlanWrite {
        let record = PlanRecord {
            folder_id: 1,
            owner_id: owner.to_string(),
            athlete_id: "runner".to_string(),
            method: "DANIELS".to_string(),
            ..Default::default()
        };
        PendingPlanWrite {
            schema_version: PLAN_WRITE_DETAIL_SCHEMA,
            id: format!("plan-{}", NEXT.fetch_add(1, Ordering::Relaxed)),
            owner_id: owner.to_string(),
            athlete_id: "runner".to_string(),
            selection_epoch: 3,
            draft_revision: 7,
            folder_name: "Synthetic plan".to_string(),
            folder_start: NaiveDate::from_ymd_opt(2026, 12, 7).unwrap(),
            start_date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
            apply: true,
            method: "DANIELS".to_string(),
            race_date: None,
            confirmed_plan: None,
            confirmed_events: Vec::new(),
            confirmed_event_dates: std::collections::BTreeMap::new(),
            replacement_start_date: None,
            workouts: vec![PendingPlanWorkout {
                day: 2,
                date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
                name: "Easy 5 mi".to_string(),
                description: "5 mi easy".to_string(),
            }],
            record,
            starting_ctl: Some(40),
            starting_atl: Some(12),
            progress: PendingPlanProgress::default(),
        }
    }

    #[wasm_bindgen_test]
    async fn browser_plan_journal_expands_after_adopting_the_folder() {
        for attempt in 0..100 {
            let owner = format!("plan-owner-{}-{attempt}", js_sys::Date::now() as u64);
            let store = BrowserOwnerStore::new(owner.clone()).unwrap();
            store
                .commission(CommissioningEvidence::StartNewSafetyHistory)
                .await
                .unwrap();
            let first = PlanWriteRecovery::begin(&store, &pending(&owner))
                .await
                .unwrap()
                .unwrap();
            let mut next = first.clone();
            next.progress.folder_id = Some(700 + attempt);
            next.progress.sent = false;
            let advanced = PlanWriteRecovery::update(&store, &first, &next)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(next, advanced);
            assert!(PlanWriteRecovery::finish(&store, &advanced).await.unwrap());
            assert!(PlanWriteRecovery::pending(&store).await.unwrap().is_empty());
        }
    }

    #[wasm_bindgen_test]
    fn browser_plan_attestation_is_bound_to_exact_step_and_fingerprint() {
        let mut pending = pending("plan-attestation");
        pending.progress.sent = true;
        let challenge = plan_challenge(&pending);
        let attestation = RecoveryAttestationV1 {
            confirmed: true,
            challenge: Some(challenge.clone()),
        };
        assert!(confirmed_challenge(&pending, Some(attestation.clone())).is_some());

        let mut stale = pending.clone();
        stale.progress.sent = false;
        assert!(confirmed_challenge(&stale, Some(attestation.clone())).is_none());

        let mut advanced = pending;
        advanced.progress.folder_id = Some(700);
        assert!(confirmed_challenge(&advanced, Some(attestation)).is_none());
    }
}
