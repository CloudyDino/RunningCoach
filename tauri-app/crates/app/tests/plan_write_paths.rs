#![cfg(not(target_arch = "wasm32"))]

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

use chrono::{Datelike, Days, NaiveDate};
use runningcoach_app::connected_session::ConnectedSession;
use runningcoach_app::folder_to_write::FolderToWrite;
use runningcoach_app::plan_write_recovery::{
    decode_pending, fingerprint, pending_intent, PendingPlanWrite, PlanRecoveryError,
    PlanWriteRecovery,
};
use runningcoach_app::plan_write_session::{PlanWriteScope, PlanWriteSession, VerificationSession};
use runningcoach_app::plan_writer::{CreateResult, PlanWriter};
use runningcoach_app::preferences_services::PreferencesServices;
use runningcoach_app::replace_token::CreateMode;
use runningcoach_app::sign_in_holder::new_app_session;
use runningcoach_app::verification_runner::VerificationRunner;
use runningcoach_app::write_coordinator::WriteCoordinator;
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preference_records::{AppPreferences, PlanRecord};
use runningcoach_data::preferences_access::{
    PreferencesAccess, PreferencesAccessException, SharedPreferencesTransform,
};
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_test_upstream::{
    FakeIntervalsUpstream, Faults, LoopbackUpstream, MatrixFuture, MatrixOutcome,
    MatrixRecoveryAction, MatrixWritePath, SyntheticIntervals, WriteMatrix,
};

#[derive(Default)]
struct MemoryPreferences {
    value: Mutex<AppPreferences>,
}

impl PreferencesAccess for MemoryPreferences {
    fn load_scoped<'a>(
        &'a self,
        _resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready(Ok(self.value.lock().unwrap().clone())))
    }

    fn update_scoped<'a>(
        &'a self,
        _resources: &'a ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        Box::pin(std::future::ready({
            let mut value = self.value.lock().unwrap();
            *value = transform(value.clone());
            Ok(value.clone())
        }))
    }
}

#[derive(Clone, Default)]
struct MemoryPlanJournal {
    intents: Arc<Mutex<BTreeMap<String, PendingIntent>>>,
    preferences: Arc<MemoryPreferences>,
}

impl MemoryPlanJournal {
    fn only(&self) -> Option<PendingPlanWrite> {
        let intents = self.intents.lock().unwrap();
        (intents.len() == 1)
            .then(|| decode_pending(intents.values().next().unwrap()).expect("valid pending plan"))
    }
}

impl PlanWriteRecovery for MemoryPlanJournal {
    fn pending(&self) -> BoxFuture<'_, Result<Vec<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            self.intents
                .lock()
                .unwrap()
                .values()
                .map(decode_pending)
                .collect()
        })
    }

    fn begin<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            let mut intents = self.intents.lock().unwrap();
            if intents.values().any(|stored| {
                stored.resources.iter().any(|left| {
                    intent
                        .resources
                        .iter()
                        .any(|right| runningcoach_app::write_reservations::conflicts(left, right))
                })
            }) {
                return Ok(None);
            }
            intents.insert(intent.id.clone(), intent);
            Ok(Some(pending.clone()))
        })
    }

    fn update<'a>(
        &'a self,
        previous: &'a PendingPlanWrite,
        next: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>> {
        Box::pin(async move {
            let previous = pending_intent(previous)?;
            let next = pending_intent(next)?;
            let mut intents = self.intents.lock().unwrap();
            if intents.get(&previous.id) != Some(&previous) {
                return Ok(None);
            }
            intents.insert(next.id.clone(), next.clone());
            Ok(Some(decode_pending(&next)?))
        })
    }

    fn finish<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<bool, PlanRecoveryError>> {
        Box::pin(async move {
            let intent = pending_intent(pending)?;
            let mut intents = self.intents.lock().unwrap();
            if intents.get(&intent.id) != Some(&intent) {
                return Ok(false);
            }
            intents.remove(&intent.id);
            Ok(true)
        })
    }

    fn with_pending<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        work: BoxFuture<'a, CreateResult>,
    ) -> BoxFuture<'a, Result<CreateResult, PlanRecoveryError>> {
        Box::pin(async move {
            let expected = pending_intent(pending)?;
            if self.intents.lock().unwrap().get(&expected.id) != Some(&expected) {
                return Err(PlanRecoveryError::new("pending plan changed"));
            }
            Ok(work.await)
        })
    }

    fn load_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        _resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>> {
        Box::pin(async move {
            let expected = pending_intent(pending)?;
            if self.intents.lock().unwrap().get(&expected.id) != Some(&expected) {
                return Err(PlanRecoveryError::new("pending plan changed"));
            }
            Ok(self.preferences.value.lock().unwrap().clone())
        })
    }

    fn update_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        _resources: &'a ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>> {
        Box::pin(async move {
            let expected = pending_intent(pending)?;
            if self.intents.lock().unwrap().get(&expected.id) != Some(&expected) {
                return Err(PlanRecoveryError::new("pending plan changed"));
            }
            let mut value = self.preferences.value.lock().unwrap();
            *value = transform(value.clone());
            Ok(value.clone())
        })
    }
}

fn client(server: &LoopbackUpstream) -> Arc<IntervalsClient> {
    Arc::new(IntervalsClient::new(
        Box::new(NativeTransport::new().unwrap()),
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
        server.api_base_url(),
        Box::new(|_| Box::pin(std::future::ready(()))),
        Box::new(|_| {}),
        Box::new(NativePlatform),
    ))
}

fn next_monday(today: NaiveDate) -> NaiveDate {
    let days = (7 - today.weekday().num_days_from_monday()) % 7;
    today.checked_add_days(Days::new(u64::from(days))).unwrap()
}

fn folder() -> FolderToWrite {
    let today = SyntheticIntervals::today();
    let folder_start = next_monday(today);
    FolderToWrite {
        name: format!("Synthetic direct {}", today),
        folder_start,
        start_date: folder_start,
        workouts: Vec::new(),
        method: runningcoach_domain::training_method::method_for(
            runningcoach_domain::training_method::MethodId::Daniels,
        ),
        race_date: None,
        record: Arc::new(move |folder_id| PlanRecord {
            folder_id,
            owner_id: SyntheticIntervals::COACH.to_string(),
            athlete_id: SyntheticIntervals::RUNNER.to_string(),
            method: "DANIELS".to_string(),
            plan_type: "BASE".to_string(),
            origin: runningcoach_data::preference_records::plan_origin::GENERATED.to_string(),
            requested_start_date: Some(folder_start),
            ..Default::default()
        }),
        starting_ctl: Some(40),
        starting_atl: Some(12),
        deviations: Vec::new(),
        deviation_slots: Default::default(),
    }
}

fn writer_session(
    server: &LoopbackUpstream,
    preferences: Arc<MemoryPreferences>,
    journal: Option<Arc<MemoryPlanJournal>>,
) -> (PlanWriter, PlanWriteScope) {
    let clock = server.profile("synthetic-plan-writer").clock;
    let session = new_app_session(
        client(server),
        SyntheticIntervals::COACH,
        vec![
            SyntheticIntervals::COACH.to_string(),
            SyntheticIntervals::RUNNER.to_string(),
        ],
        Arc::new(WriteCoordinator::new()),
        PreferencesServices::new(preferences),
        move || clock.now(),
        |instant| instant.date_naive(),
        Default::default(),
        None,
    )
    .unwrap();
    session.select(SyntheticIntervals::RUNNER).unwrap();
    let scope = PlanWriteScope {
        owner_id: session.owner_id().to_string(),
        athlete_id: session.selected_athlete_id(),
        selection_epoch: session.selection_epoch(),
        draft_revision: 7,
    };
    let write_session: Arc<dyn PlanWriteSession> = session.clone();
    let verification: Arc<dyn VerificationSession> = session;
    let recovery: Option<Arc<dyn PlanWriteRecovery>> =
        journal.map(|journal| journal as Arc<dyn PlanWriteRecovery>);
    (
        PlanWriter::new(
            write_session,
            Arc::new(VerificationRunner::new(verification)),
            recovery,
        ),
        scope,
    )
}

#[tokio::test]
async fn direct_create_writes_the_folder_details_and_verifies_a_receipt() {
    let server = LoopbackUpstream::start();
    let (writer, scope) = writer_session(&server, Arc::new(MemoryPreferences::default()), None);

    let to_write = folder();
    let result = writer
        .write(to_write.clone(), CreateMode::CreateOnly, &scope, None)
        .await
        .unwrap();
    assert!(
        matches!(result, CreateResult::Success { ref workout_ids, applied: false, .. } if workout_ids.is_empty()),
        "{result:?}"
    );
    let calls = server.fake().requests();
    assert!(calls.iter().any(|request| {
        request.method == "POST" && request.path.ends_with("/athlete/i900001/folders")
    }));
    assert!(calls.iter().any(|request| {
        request.method == "PUT" && request.path.contains("/athlete/i900001/folders/")
    }));
    assert!(server.fake().writes().iter().all(|write| {
        !write.path.contains("/workouts") && !write.path.ends_with("/training-plan")
    }));
    let writes = server.fake().writes().len();
    let duplicate = writer
        .write(to_write, CreateMode::CreateOnly, &scope, None)
        .await
        .unwrap();
    assert!(matches!(duplicate, CreateResult::FolderExists { .. }));
    assert_eq!(writes, server.fake().writes().len());
}

#[tokio::test]
async fn stale_scope_and_duplicate_name_send_zero_mutations() {
    let server = LoopbackUpstream::start();
    let (writer, mut scope) = writer_session(&server, Arc::new(MemoryPreferences::default()), None);
    scope.selection_epoch -= 1;
    assert!(writer
        .write(folder(), CreateMode::CreateOnly, &scope, None)
        .await
        .is_err());
    assert!(server.fake().writes().is_empty());
}

#[tokio::test]
async fn direct_create_and_apply_uses_only_the_reviewed_replacement() {
    let server = LoopbackUpstream::start();
    let (writer, scope) = writer_session(&server, Arc::new(MemoryPreferences::default()), None);
    let to_write = folder();
    let review = writer
        .review_replace(&scope, Some(to_write.start_date))
        .await
        .unwrap();
    let reviewed: std::collections::BTreeSet<_> = review.token.event_ids().into_iter().collect();

    let result = writer
        .write(
            to_write,
            CreateMode::CreateAndApply,
            &scope,
            Some(&review.token),
        )
        .await
        .unwrap();
    assert!(
        matches!(result, CreateResult::Success { applied: true, .. }),
        "{result:?}"
    );
    let writes = server.fake().writes();
    assert!(writes
        .iter()
        .any(|request| request.method == "PUT" && request.path.ends_with("/training-plan")));
    assert!(writes
        .iter()
        .filter(|request| request.method == "DELETE")
        .all(|request| {
            request
                .path
                .split('/')
                .next_back()
                .and_then(|value| value.parse::<i64>().ok())
                .is_some_and(|id| reviewed.contains(&id))
        }));
}

#[tokio::test]
async fn hard_effort_and_manual_race_inputs_persist_without_remote_writes() {
    let server = LoopbackUpstream::start();
    let preferences = Arc::new(MemoryPreferences::default());
    let (writer, scope) = writer_session(&server, Arc::clone(&preferences), None);
    writer
        .persist_draft_inputs(
            &scope,
            std::collections::BTreeSet::from(["activity-2".to_string(), "activity-1".to_string()]),
        )
        .await
        .unwrap();
    let race = ManualRaceResult {
        date: SyntheticIntervals::today(),
        distance_m: 10_000.0,
        time_sec: 2_400.0,
    };
    writer
        .persist_race_result(&scope, race.clone())
        .await
        .unwrap();
    writer
        .persist_race_result(&scope, race.clone())
        .await
        .unwrap();
    let stored = preferences
        .value
        .lock()
        .unwrap()
        .settings(SyntheticIntervals::RUNNER);
    assert_eq!(
        vec!["activity-1".to_string(), "activity-2".to_string()],
        stored
            .hard_effort_activity_ids
            .iter()
            .cloned()
            .collect::<Vec<_>>()
    );
    assert_eq!(1, stored.manual_race_results.len());
    drop(stored);

    let writes = server.fake().writes().len();
    assert!(writer
        .persist_race_result(
            &scope,
            ManualRaceResult {
                distance_m: 0.0,
                ..race
            },
        )
        .await
        .is_err());
    assert_eq!(writes, server.fake().writes().len());
}

struct RecoverablePlanPath {
    server: LoopbackUpstream,
    writer: PlanWriter,
    scope: PlanWriteScope,
    journal: Arc<MemoryPlanJournal>,
}

impl RecoverablePlanPath {
    fn new() -> Self {
        let server = LoopbackUpstream::start();
        let preferences = Arc::new(MemoryPreferences::default());
        let journal = Arc::new(MemoryPlanJournal {
            preferences: Arc::clone(&preferences),
            ..Default::default()
        });
        let (writer, scope) = writer_session(&server, preferences, Some(Arc::clone(&journal)));
        Self {
            server,
            writer,
            scope,
            journal,
        }
    }

    async fn execute_once(&self) -> CreateResult {
        self.writer
            .write(folder(), CreateMode::CreateOnly, &self.scope, None)
            .await
            .expect("write scope")
    }
}

fn matrix_outcome(result: CreateResult) -> MatrixOutcome {
    match result {
        CreateResult::Success { .. } => MatrixOutcome::Succeeded,
        CreateResult::Busy => MatrixOutcome::Busy,
        CreateResult::NeedsReplaceConfirmation(_) | CreateResult::FolderExists { .. } => {
            MatrixOutcome::Blocked
        }
        CreateResult::Failure {
            pending_write_id: Some(_),
            ..
        } => MatrixOutcome::Uncertain,
        CreateResult::Failure { .. } => MatrixOutcome::Failed,
    }
}

impl MatrixWritePath for RecoverablePlanPath {
    fn upstream(&self) -> FakeIntervalsUpstream {
        self.server.fake().clone()
    }

    fn execute(&mut self) -> MatrixFuture<'_, MatrixOutcome> {
        Box::pin(async move { matrix_outcome(self.execute_once().await) })
    }

    fn recover(
        &mut self,
        action: MatrixRecoveryAction,
        attestation: bool,
    ) -> MatrixFuture<'_, MatrixOutcome> {
        Box::pin(async move {
            let Some(pending) = self.journal.only() else {
                return MatrixOutcome::Blocked;
            };
            if action != MatrixRecoveryAction::Check && !attestation {
                return MatrixOutcome::Blocked;
            }
            match action {
                MatrixRecoveryAction::Check => matrix_outcome(
                    self.writer
                        .resume(&pending.id, false)
                        .await
                        .expect("resume"),
                ),
                MatrixRecoveryAction::SendAgain => {
                    matrix_outcome(self.writer.resume(&pending.id, true).await.expect("resume"))
                }
                MatrixRecoveryAction::Release => match self.writer.abandon(&pending.id).await {
                    runningcoach_app::plan_writer::PlanAbandonResult::Abandoned(_) => {
                        MatrixOutcome::Succeeded
                    }
                    _ => MatrixOutcome::Blocked,
                },
            }
        })
    }
}

#[tokio::test]
async fn recoverable_plan_create_passes_the_shared_fault_matrix() {
    for _ in 0..100 {
        let observations = WriteMatrix::new(RecoverablePlanPath::new)
            .run_all_infrastructure_cases()
            .await;
        assert!(observations.iter().all(|item| item.fault_applied));
    }
}

#[tokio::test]
async fn send_again_requires_the_current_exact_step_attestation() {
    let path = RecoverablePlanPath::new();
    let fault = path.server.fake().script(
        Some("PUT"),
        ".*/folders/[0-9]+$",
        0,
        1,
        Faults::transport_failure(),
    );
    assert!(matches!(
        path.execute_once().await,
        CreateResult::Failure {
            pending_write_id: Some(_),
            ..
        }
    ));
    assert_eq!(1, fault.applied());
    let pending = path.journal.only().expect("pending plan");
    assert!(pending.progress.sent, "{pending:?}");
    let writes = path.server.fake().writes().len();

    let stale = path
        .writer
        .resume_attested(&pending.id, pending.step(), "stale-fingerprint")
        .await
        .unwrap();
    assert!(matches!(stale, CreateResult::Failure { .. }));
    assert_eq!(writes, path.server.fake().writes().len());

    let current = path.journal.only().expect("unchanged pending plan");
    assert_eq!(pending, current);
    assert_eq!(fingerprint(&pending), fingerprint(&current));
    assert!(current.progress.sent);
    let resumed = path
        .writer
        .resume_attested(&pending.id, pending.step(), &fingerprint(&pending))
        .await
        .unwrap();
    assert!(
        matches!(resumed, CreateResult::Success { .. }),
        "{resumed:?}"
    );
    assert!(path.journal.only().is_none());
}
