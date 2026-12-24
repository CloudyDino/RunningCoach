#![cfg(not(target_arch = "wasm32"))]

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

use chrono::NaiveDate;
use runningcoach_app::athlete_reads::AthleteReads;
use runningcoach_app::availability_service::{
    availability_change_pending_intent, AvailabilityChangePendingDetailV1,
    AvailabilityPendingMutations, AvailabilityRecoveryAction, AvailabilityService,
    SpanEditorTarget, SpanRecoveryError, SpanSaveOperation, SpanWriteResult,
};
use runningcoach_app::selected_athlete_session::{
    AthleteSelectionSnapshot, SelectedAthleteSession, SelectionChanges, SelectionCommitToken,
};
use runningcoach_app::write_coordinator::{WriteAccess, WriteCoordinator};
use runningcoach_app::write_reservations;
use runningcoach_data::dtos::AvailabilityCategory;
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_domain::availability::Availability;
use runningcoach_test_upstream::{
    FakeIntervalsUpstream, Faults, LoopbackUpstream, MatrixFuture, MatrixOutcome,
    MatrixRecoveryAction, MatrixWritePath, SyntheticIntervals, WriteMatrix,
};
use serde_json::Value;

#[derive(Clone, Default)]
struct MemoryJournal {
    intents: Arc<Mutex<BTreeMap<String, PendingIntent>>>,
}

impl MemoryJournal {
    fn only(&self) -> Option<PendingIntent> {
        let intents = self.intents.lock().unwrap();
        (intents.len() == 1).then(|| intents.values().next().unwrap().clone())
    }
}

impl AvailabilityPendingMutations for MemoryJournal {
    fn pending<'a>(
        &'a self,
        _athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move { Ok(self.intents.lock().unwrap().values().cloned().collect()) })
    }

    fn begin<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>> {
        Box::pin(async move {
            let mut intents = self.intents.lock().unwrap();
            if intents.values().any(|stored| {
                stored.resources.iter().any(|left| {
                    intent
                        .resources
                        .iter()
                        .any(|right| write_reservations::conflicts(left, right))
                })
            }) {
                return Ok(false);
            }
            intents.insert(intent.id.clone(), intent.clone());
            Ok(true)
        })
    }

    fn advance<'a>(
        &'a self,
        intent: &'a PendingIntent,
        progress: Value,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move {
            let mut intents = self.intents.lock().unwrap();
            if intents.get(&intent.id) != Some(intent) {
                return Ok(None);
            }
            let mut next = intent.clone();
            next.details
                .as_object_mut()
                .expect("details are an object")
                .insert("progress".to_string(), progress);
            intents.insert(intent.id.clone(), next.clone());
            Ok(Some(next))
        })
    }

    fn expand<'a>(
        &'a self,
        previous: &'a PendingIntent,
        next: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<Option<PendingIntent>, SpanRecoveryError>> {
        Box::pin(async move {
            let mut intents = self.intents.lock().unwrap();
            if intents.get(&previous.id) != Some(previous) {
                return Ok(None);
            }
            intents.insert(next.id.clone(), next.clone());
            Ok(Some(next.clone()))
        })
    }

    fn with_pending<'a>(
        &'a self,
        intent: &'a PendingIntent,
        work: BoxFuture<'a, SpanWriteResult>,
    ) -> BoxFuture<'a, Result<SpanWriteResult, SpanRecoveryError>> {
        Box::pin(async move {
            {
                let intents = self.intents.lock().unwrap();
                if intents.get(&intent.id) != Some(intent) {
                    return Err(SpanRecoveryError::new("pending intent changed"));
                }
            }
            let result = work.await;
            if matches!(
                result,
                SpanWriteResult::Saved { .. } | SpanWriteResult::Removed
            ) {
                let mut intents = self.intents.lock().unwrap();
                if intents.get(&intent.id) != Some(intent) {
                    return Err(SpanRecoveryError::new("pending intent changed"));
                }
                intents.remove(&intent.id);
            }
            Ok(result)
        })
    }

    fn finish<'a>(
        &'a self,
        intent: &'a PendingIntent,
    ) -> BoxFuture<'a, Result<bool, SpanRecoveryError>> {
        Box::pin(async move {
            let mut intents = self.intents.lock().unwrap();
            if intents.get(&intent.id) != Some(intent) {
                return Ok(false);
            }
            intents.remove(&intent.id);
            Ok(true)
        })
    }
}

struct TestSession {
    reads: AthleteReads,
    writes: WriteCoordinator,
}

impl SelectedAthleteSession for TestSession {
    fn client(&self) -> &IntervalsClient {
        self.reads.client()
    }

    fn selected_athlete_id(&self) -> String {
        self.reads.selected_athlete_id()
    }

    fn selection_epoch(&self) -> i64 {
        self.reads.selection_epoch()
    }

    fn selection_snapshot(&self) -> AthleteSelectionSnapshot {
        AthleteSelectionSnapshot {
            athlete_ids: self.reads.athlete_ids(),
            selected_athlete_id: self.reads.selected_athlete_id(),
            epoch: self.reads.selection_epoch(),
        }
    }

    fn selection_changes(&self) -> SelectionChanges {
        self.reads.selection_changes()
    }

    fn selection_commit_token(&self) -> SelectionCommitToken {
        SelectionCommitToken {
            athlete_id: self.reads.selected_athlete_id(),
            epoch: self.reads.selection_epoch(),
        }
    }

    fn is_selection_current(&self, token: &SelectionCommitToken) -> bool {
        self.reads.selected_athlete_id() == token.athlete_id
            && self.reads.selection_epoch() == token.epoch
    }

    fn writes(&self) -> &dyn WriteAccess {
        &self.writes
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

fn session(server: &LoopbackUpstream) -> Arc<TestSession> {
    let reads = AthleteReads::new(
        client(server),
        SyntheticIntervals::COACH,
        vec![
            SyntheticIntervals::COACH.to_string(),
            SyntheticIntervals::RUNNER.to_string(),
        ],
        UtcClock::now,
        |instant| instant.date_naive(),
    );
    reads.select(SyntheticIntervals::RUNNER).unwrap();
    Arc::new(TestSession {
        reads,
        writes: WriteCoordinator::new(),
    })
}

struct UtcClock;

impl UtcClock {
    fn now() -> chrono::DateTime<chrono::Utc> {
        SyntheticIntervals::today()
            .and_hms_opt(12, 0, 0)
            .unwrap()
            .and_utc()
    }
}

enum PathKind {
    Create,
    Change,
}

struct AvailabilityPath {
    kind: PathKind,
    server: LoopbackUpstream,
    service: AvailabilityService,
    journal: MemoryJournal,
}

impl AvailabilityPath {
    fn new(kind: PathKind) -> Self {
        let server = LoopbackUpstream::start();
        let journal = MemoryJournal::default();
        let service = AvailabilityService::with_pending_mutations(
            session(&server),
            Arc::new(journal.clone()),
        );
        Self {
            kind,
            server,
            service,
            journal,
        }
    }

    async fn run_once(&self) -> SpanWriteResult {
        match self.kind {
            PathKind::Create => {
                let ticket = self
                    .service
                    .open_span_editor(
                        SyntheticIntervals::today(),
                        SpanEditorTarget::New {
                            category: AvailabilityCategory::Holiday,
                            first: date("2027-01-10"),
                            last: date("2027-01-11"),
                        },
                    )
                    .await;
                let intent = ticket.create_report_intent_ref.expect("create ref");
                let fields = ticket.fields.expect("initial fields");
                self.service
                    .save_span(SpanSaveOperation::Create {
                        intent_ref: intent,
                        fields,
                    })
                    .await
            }
            PathKind::Change => {
                let row = self
                    .service
                    .issue_checked_row(
                        SyntheticIntervals::today(),
                        SyntheticIntervals::HOLIDAY_EVENT,
                        date("2026-12-24"),
                        date("2026-12-26"),
                    )
                    .await
                    .expect("checked row");
                let ticket = self
                    .service
                    .open_span_editor(
                        SyntheticIntervals::today(),
                        SpanEditorTarget::Existing {
                            checked_row_ref: row,
                        },
                    )
                    .await;
                let checked = ticket.checked_row_ref.expect("checked ticket ref");
                let mut fields = ticket.fields.expect("checked fields");
                fields.last = date("2026-12-27");
                fields.name = "Synthetic holiday changed".to_string();
                self.service
                    .save_span(SpanSaveOperation::Edit {
                        checked_row_ref: checked,
                        fields,
                    })
                    .await
            }
        }
    }
}

impl MatrixWritePath for AvailabilityPath {
    fn upstream(&self) -> FakeIntervalsUpstream {
        self.server.fake().clone()
    }

    fn execute(&mut self) -> MatrixFuture<'_, MatrixOutcome> {
        Box::pin(async move { outcome(self.run_once().await) })
    }

    fn recover(
        &mut self,
        action: MatrixRecoveryAction,
        attestation: bool,
    ) -> MatrixFuture<'_, MatrixOutcome> {
        Box::pin(async move {
            if action == MatrixRecoveryAction::SendAgain {
                return MatrixOutcome::Blocked;
            }
            if action == MatrixRecoveryAction::Release && !attestation {
                return MatrixOutcome::Blocked;
            }
            let Some(intent) = self.journal.only() else {
                return MatrixOutcome::Blocked;
            };
            let action = match action {
                MatrixRecoveryAction::Check => AvailabilityRecoveryAction::Check,
                MatrixRecoveryAction::Release => AvailabilityRecoveryAction::Release,
                MatrixRecoveryAction::SendAgain => return MatrixOutcome::Blocked,
            };
            outcome(self.service.recover_intent(&intent, action).await)
        })
    }
}

fn outcome(result: SpanWriteResult) -> MatrixOutcome {
    match result {
        SpanWriteResult::Saved { .. }
        | SpanWriteResult::AlreadyThere
        | SpanWriteResult::Removed
        | SpanWriteResult::NotThere => MatrixOutcome::Succeeded,
        SpanWriteResult::Changed { .. } | SpanWriteResult::Stale { .. } => MatrixOutcome::Stale,
        SpanWriteResult::Gone | SpanWriteResult::NotWritable { .. } => MatrixOutcome::Blocked,
        SpanWriteResult::Unconfirmed { .. } => MatrixOutcome::Uncertain,
        SpanWriteResult::Refused { .. } => MatrixOutcome::Blocked,
        SpanWriteResult::Failed { .. } => MatrixOutcome::Failed,
        SpanWriteResult::Busy => MatrixOutcome::Busy,
    }
}

fn date(value: &str) -> NaiveDate {
    value.parse().unwrap()
}

#[tokio::test]
async fn availability_create_passes_the_write_path_matrix() {
    for _ in 0..100 {
        let matrix = WriteMatrix::new(|| AvailabilityPath::new(PathKind::Create));
        let observations = matrix.run_all_infrastructure_cases().await;
        assert!(observations.iter().all(|item| item.fault_applied));
    }
}

#[tokio::test]
async fn availability_changes_pass_the_write_path_matrix() {
    for _ in 0..100 {
        let matrix = WriteMatrix::new(|| AvailabilityPath::new(PathKind::Change));
        let observations = matrix.run_all_infrastructure_cases().await;
        assert!(observations.iter().all(|item| item.fault_applied));
    }
}

async fn stale_recovery_once() {
    let path = AvailabilityPath::new(PathKind::Change);
    let rule = path
        .server
        .fake()
        .script(Some("PUT"), ".*", 0, 1, Faults::drop_write());
    assert!(matches!(
        path.run_once().await,
        SpanWriteResult::Unconfirmed { .. }
    ));
    assert_eq!(1, rule.applied());
    let old = path.journal.only().expect("old pending change");
    let mut detail =
        serde_json::from_value::<AvailabilityChangePendingDetailV1>(old.details.clone()).unwrap();
    detail.id = "newer-change".to_string();
    let newer = availability_change_pending_intent(detail).unwrap();
    {
        let mut intents = path.journal.intents.lock().unwrap();
        intents.clear();
        intents.insert(newer.id.clone(), newer.clone());
    }
    let writes = path.server.fake().writes().len();

    let result = path
        .service
        .recover_intent(&old, AvailabilityRecoveryAction::Check)
        .await;
    assert!(matches!(result, SpanWriteResult::Stale { .. }));
    assert_eq!(Some(newer), path.journal.only());
    assert_eq!(writes, path.server.fake().writes().len());
}

#[tokio::test]
async fn stale_recovery_cannot_settle_a_newer_change_for_the_same_event() {
    for _ in 0..100 {
        stale_recovery_once().await;
    }
}

async fn report_once() {
    let server = LoopbackUpstream::start();
    let journal = MemoryJournal::default();
    let service = AvailabilityService::with_pending_mutations(session(&server), Arc::new(journal));
    let ticket = service
        .open_span_editor(
            SyntheticIntervals::today(),
            SpanEditorTarget::New {
                category: AvailabilityCategory::Injured,
                first: date("2026-12-05"),
                last: date("2026-12-07"),
            },
        )
        .await;
    let intent = ticket.create_report_intent_ref.expect("report intent");
    let fields = ticket.fields.expect("report fields");
    let created = service
        .save_span(SpanSaveOperation::Report {
            intent_ref: intent,
            fields: fields.clone(),
        })
        .await;
    let event = match created {
        SpanWriteResult::Saved { span } => server
            .fake()
            .state()
            .events_of(SyntheticIntervals::RUNNER)
            .into_iter()
            .find(|event| event.id == span.event_id)
            .expect("reported event"),
        result => panic!("unexpected report result: {result:?}"),
    };
    let active = event.external_id.expect("active report marker");
    let event_id = event.id;
    assert!(
        runningcoach_domain::calendar_span::InjuryReportMarker::parse(&active)
            .is_some_and(|marker| marker.is_active())
    );

    let row = service
        .issue_checked_row(
            SyntheticIntervals::today(),
            event_id,
            fields.first,
            fields.last,
        )
        .await
        .expect("checked report row");
    let ticket = service
        .open_span_editor(
            SyntheticIntervals::today(),
            SpanEditorTarget::Existing {
                checked_row_ref: row,
            },
        )
        .await;
    let resolved = service
        .resolve_span(
            ticket.checked_row_ref.expect("resolve ref"),
            SyntheticIntervals::today(),
        )
        .await;
    assert!(matches!(resolved, SpanWriteResult::Saved { .. }));
    let event = server
        .fake()
        .state()
        .events_of(SyntheticIntervals::RUNNER)
        .into_iter()
        .find(|event| event.id == event_id)
        .expect("resolved event");
    let resolved_id = event.external_id.expect("resolved marker");
    let marker =
        runningcoach_domain::calendar_span::InjuryReportMarker::parse(&resolved_id).unwrap();
    assert_eq!(
        runningcoach_domain::calendar_span::InjuryReportMarker::parse(&active)
            .unwrap()
            .id(),
        marker.id()
    );
    assert_eq!(Some(SyntheticIntervals::today()), marker.resolved_on());
    assert_eq!(Some("2026-12-07T00:00:00"), event.end_date_local.as_deref());
}

#[tokio::test]
async fn availability_create_replay_check_and_change_ticket_loops_are_stable() {
    for _ in 0..100 {
        let baseline = WriteMatrix::new(|| AvailabilityPath::new(PathKind::Create))
            .run()
            .await;
        assert_eq!(MatrixOutcome::Succeeded, baseline.outcome);
        assert_eq!(1, baseline.attempted_writes);

        let baseline = WriteMatrix::new(|| AvailabilityPath::new(PathKind::Change))
            .run()
            .await;
        assert_eq!(MatrixOutcome::Succeeded, baseline.outcome);
        assert_eq!(1, baseline.attempted_writes);
    }
}

#[tokio::test]
async fn report_create_and_resolve_keep_the_same_strict_marker_identity() {
    for _ in 0..100 {
        report_once().await;
    }
}

async fn legacy_fixture_once() {
    let state = SyntheticIntervals::state_with_legacy_span_tags();
    let server = LoopbackUpstream::start_with_state(state);
    let session = session(&server);
    let service = AvailabilityService::new(session);
    let reads = service
        .issue_checked_row(
            SyntheticIntervals::today(),
            SyntheticIntervals::LEGACY_ACTIVE_SPAN,
            date("2026-12-01"),
            date("2026-12-10"),
        )
        .await
        .expect("ordinary old tag remains readable");
    let ticket = service
        .open_span_editor(
            SyntheticIntervals::today(),
            SpanEditorTarget::Existing {
                checked_row_ref: reads.clone(),
            },
        )
        .await;
    assert!(ticket.refusal.is_none());
    assert!(!ticket
        .allowed_actions
        .contains(&runningcoach_app::availability_service::SpanEditorAction::Resolve));
    assert_eq!(Some(reads), ticket.checked_row_ref);
    assert!(server.fake().writes().is_empty());

    let events = server.fake().state().events_of(SyntheticIntervals::RUNNER);
    let mapped = events
        .into_iter()
        .map(|event| {
            let dto: runningcoach_data::dtos::EventDto =
                serde_json::from_value(serde_json::to_value(event).unwrap()).unwrap();
            runningcoach_app::dto_mapping::event(&dto).unwrap()
        })
        .collect::<Vec<_>>();
    let spans = runningcoach_domain::calendar_span::EventSpans::spans(&mapped);
    let legacy = spans
        .iter()
        .find(|span| span.event_id == SyntheticIntervals::LEGACY_ACTIVE_SPAN)
        .expect("legacy active span");
    assert_eq!("2026-12-01", legacy.first.to_string());
    assert_eq!(Availability::Unavailable, legacy.availability);
    assert!(spans.iter().all(|span| span.injury_resolved_on().is_none()));
    assert!(spans.iter().all(|span| !span.injury_report_event()));
}

#[tokio::test]
async fn legacy_injury_tags_are_ordinary_calendar_events() {
    for _ in 0..100 {
        legacy_fixture_once().await;
    }
}
