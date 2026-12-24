//! Browser journal and recovery bindings for the shared availability service.

use std::rc::Rc;

use chrono::NaiveDate;
use runningcoach_app::availability_service::{
    AvailabilityPendingMutations, AvailabilityRecoveryAction, AvailabilityService,
    SpanRecoveryError, SpanWriteResult, AVAILABILITY_CHANGE_OPERATION,
    AVAILABILITY_CREATE_OPERATION,
};
use runningcoach_app::write_reservations;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::reservation::ResourceSet;
use serde_json::Value;

use crate::browser_store::{BrowserOwnerStore, BrowserStoreError};
use crate::session::{
    CommandErrorV1, RecoveryActionV1, RecoveryAttestationV1, RecoveryChallengeV1, RecoveryHandler,
    RecoveryPortFailure, RecoveryRouter,
};

fn recovery_error(error: BrowserStoreError) -> SpanRecoveryError {
    SpanRecoveryError::new(error.to_string())
}

impl AvailabilityPendingMutations for BrowserOwnerStore {
    fn pending<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move {
            let scope = ResourceSet::new([write_reservations::availability_span(
                athlete_id,
                NaiveDate::MIN,
                NaiveDate::MAX,
            )]);
            self.pending(&scope).await.map_err(recovery_error)
        })
    }

    fn begin<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>> {
        Box::pin(async move {
            self.begin(intent).await.map_err(recovery_error)?;
            Ok(true)
        })
    }

    fn advance<'a>(
        &'a self,
        intent: &'a PendingIntent,
        progress: Value,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move {
            self.advance(intent, progress)
                .await
                .map(Some)
                .map_err(recovery_error)
        })
    }

    fn expand<'a>(
        &'a self,
        previous: &'a PendingIntent,
        next: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move {
            self.expand(previous, next)
                .await
                .map(Some)
                .map_err(recovery_error)
        })
    }

    fn with_pending<'a>(
        &'a self,
        intent: &'a PendingIntent,
        work: BoxFuture<'a, SpanWriteResult>,
    ) -> BoxFuture<'a, Result<SpanWriteResult, SpanRecoveryError>> {
        Box::pin(async move {
            self.with_pending(&intent.resources, intent, move |context| {
                Box::pin(async move {
                    let result = work.await;
                    if matches!(
                        result,
                        SpanWriteResult::Saved { .. } | SpanWriteResult::Removed
                    ) {
                        context.finish(intent).await?;
                    }
                    Ok(result)
                })
            })
            .await
            .map_err(recovery_error)
        })
    }

    fn finish<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>> {
        Box::pin(async move {
            self.with_pending(&intent.resources, intent, |context| {
                Box::pin(async move { context.finish(intent).await })
            })
            .await
            .map_err(recovery_error)?;
            Ok(true)
        })
    }
}

/// F4 still owns the route; this handler supplies only the availability operation-specific
/// read/release dispatch.
pub struct BrowserAvailabilityRecovery {
    service: Rc<AvailabilityService>,
}

impl BrowserAvailabilityRecovery {
    pub fn new(service: Rc<AvailabilityService>) -> Self {
        Self { service }
    }

    pub fn register(self, router: &RecoveryRouter) -> Result<(), CommandErrorV1> {
        let handler: Rc<dyn RecoveryHandler> = Rc::new(self);
        router.register_handler(AVAILABILITY_CREATE_OPERATION, Rc::clone(&handler))?;
        router.register_handler(AVAILABILITY_CHANGE_OPERATION, handler)
    }
}

impl RecoveryHandler for BrowserAvailabilityRecovery {
    fn recover<'a>(
        &'a self,
        intent: &'a PendingIntent,
        action: RecoveryActionV1,
        attestation: Option<RecoveryAttestationV1>,
    ) -> BoxFuture<'a, Result<Option<RecoveryChallengeV1>, RecoveryPortFailure>> {
        Box::pin(async move {
            let action = match action {
                RecoveryActionV1::Check => AvailabilityRecoveryAction::Check,
                RecoveryActionV1::Release if attestation.is_some_and(|value| value.confirmed) => {
                    AvailabilityRecoveryAction::Release
                }
                RecoveryActionV1::Release | RecoveryActionV1::SendAgain => {
                    return Err(RecoveryPortFailure::failed())
                }
            };
            match self.service.recover_intent(intent, action).await {
                SpanWriteResult::Saved { .. }
                | SpanWriteResult::AlreadyThere
                | SpanWriteResult::Changed { .. }
                | SpanWriteResult::Gone
                | SpanWriteResult::Removed
                | SpanWriteResult::NotThere => Ok(None),
                _ => Err(RecoveryPortFailure::failed()),
            }
        })
    }
}

#[cfg(all(test, target_arch = "wasm32", feature = "browser-tests"))]
mod tests {
    use chrono::NaiveDate;
    use runningcoach_app::availability_service::{
        availability_create_pending_intent, AvailabilityCreatePendingDetailV1, SpanFields,
        AVAILABILITY_DETAIL_SCHEMA,
    };
    use runningcoach_data::commissioning::CommissioningEvidence;
    use runningcoach_data::dtos::AvailabilityCategory;
    use runningcoach_domain::availability::Availability;
    use wasm_bindgen_test::wasm_bindgen_test;

    use super::*;

    #[wasm_bindgen_test]
    async fn browser_availability_guard_holds_begin_advance_and_finish_through_work() {
        for attempt in 0..100 {
            let owner = format!("availability-{}-{attempt}", js_sys::Date::now() as u64);
            let store = BrowserOwnerStore::new(owner.clone()).unwrap();
            store
                .commission(CommissioningEvidence::StartNewSafetyHistory)
                .await
                .unwrap();
            let first = NaiveDate::from_ymd_opt(2026, 12, 21).unwrap();
            let detail = AvailabilityCreatePendingDetailV1 {
                schema_version: AVAILABILITY_DETAIL_SCHEMA,
                athlete_id: owner,
                intent_id: "browser-intent".to_string(),
                fields: SpanFields::new(
                    AvailabilityCategory::Holiday,
                    first,
                    first,
                    Availability::Unavailable,
                    None,
                    "Synthetic holiday",
                    Option::<String>::None,
                )
                .unwrap(),
                external_id: "rc:span:v1:123e4567-e89b-12d3-a456-426614174000".to_string(),
                progress: None,
            };
            let intent = availability_create_pending_intent(detail).unwrap();
            let began = AvailabilityPendingMutations::begin(&store, &intent)
                .await
                .unwrap();
            assert!(began);
            let advanced = AvailabilityPendingMutations::advance(
                &store,
                &intent,
                serde_json::json!("sending"),
            )
            .await
            .unwrap()
            .unwrap();
            let result = AvailabilityPendingMutations::with_pending(
                &store,
                &advanced,
                Box::pin(async { SpanWriteResult::Removed }),
            )
            .await
            .unwrap();
            assert_eq!(SpanWriteResult::Removed, result);
            assert!(store.pending(&advanced.resources).await.unwrap().is_empty());
        }
    }
}
