//! Reusable write-path matrix infrastructure. Operation slices add rows; the driver owns faults
//! and accounting against the single synthetic upstream.

use std::collections::BTreeSet;
use std::future::Future;
use std::pin::Pin;

use crate::{FakeIntervalsUpstream, Faults, UpstreamBehavior, ANY_WRITE};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MatrixOutcome {
    Succeeded,
    Failed,
    Blocked,
    Stale,
    Busy,
    Uncertain,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MatrixFault {
    LandThenFail,
    LandThenDisconnect,
    DropWrite,
    TransportFailure,
}

impl MatrixFault {
    pub const ALL: [Self; 4] = [
        Self::LandThenFail,
        Self::LandThenDisconnect,
        Self::DropWrite,
        Self::TransportFailure,
    ];

    pub fn must_land(self) -> bool {
        matches!(self, Self::LandThenFail | Self::LandThenDisconnect)
    }

    fn behavior(self) -> UpstreamBehavior {
        match self {
            Self::LandThenFail => Faults::land_then_fail(),
            Self::LandThenDisconnect => Faults::land_then_disconnect(),
            Self::DropWrite => Faults::drop_write(),
            Self::TransportFailure => Faults::transport_failure(),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MatrixRecoveryAction {
    Check,
    SendAgain,
    Release,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MatrixObservation {
    pub outcome: MatrixOutcome,
    pub attempted_writes: usize,
    pub landed_writes: usize,
    pub fault_applied: bool,
}

/// One operation row. `fresh` in `WriteMatrix` supplies independent state per scenario.
pub trait MatrixWritePath {
    fn upstream(&self) -> FakeIntervalsUpstream;
    fn execute(&mut self) -> MatrixFuture<'_, MatrixOutcome>;
    fn recover(
        &mut self,
        action: MatrixRecoveryAction,
        attestation: bool,
    ) -> MatrixFuture<'_, MatrixOutcome>;
}

pub type MatrixFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

pub struct WriteMatrix<F> {
    fresh: F,
}

impl<P, F> WriteMatrix<F>
where
    P: MatrixWritePath,
    F: Fn() -> P,
{
    pub fn new(fresh: F) -> Self {
        Self { fresh }
    }

    pub async fn run(&self) -> MatrixObservation {
        self.run_path((self.fresh)()).await
    }

    pub async fn run_fault(&self, write_index: usize, fault: MatrixFault) -> MatrixObservation {
        self.run_behavior(write_index, fault.behavior()).await
    }

    /// Runs any F5b behavior at the selected write, including hangs and external-edit scripts.
    pub async fn run_behavior(
        &self,
        write_index: usize,
        behavior: UpstreamBehavior,
    ) -> MatrixObservation {
        assert!(write_index > 0, "write indices are one-based");
        let mut path = (self.fresh)();
        let rule = path
            .upstream()
            .script(Some(ANY_WRITE), ".*", write_index - 1, 1, behavior);
        let mut observation = self.run_path_internal(&mut path).await;
        observation.fault_applied = rule.applied() == 1;
        observation
    }

    pub async fn run_all_infrastructure_cases(&self) -> Vec<MatrixObservation> {
        let baseline = self.run().await;
        assert!(baseline.outcome == MatrixOutcome::Succeeded);
        assert!(baseline.attempted_writes > 0);
        let mut observations = Vec::new();
        for write_index in 1..=baseline.attempted_writes {
            for fault in MatrixFault::ALL {
                let observation = self.run_fault(write_index, fault).await;
                assert!(
                    observation.fault_applied,
                    "the requested fault was not reached"
                );
                assert_outcome_matches_landed(&observation);
                if fault.must_land() {
                    assert!(
                        observation.landed_writes > 0,
                        "a land-then-* fault did not commit"
                    );
                }
                if observation.outcome == MatrixOutcome::Uncertain {
                    let recovered = self
                        .recover_faulted_without_write(
                            write_index,
                            fault,
                            MatrixRecoveryAction::Check,
                            false,
                        )
                        .await;
                    assert_outcome_matches_landed(&recovered);
                }
                observations.push(observation);
            }
        }
        assert_eq!(
            MatrixOutcome::Blocked,
            self.recover_without_write(MatrixRecoveryAction::Release, false)
                .await
                .outcome
        );
        assert_eq!(
            MatrixOutcome::Blocked,
            self.recover_without_write(MatrixRecoveryAction::SendAgain, false)
                .await
                .outcome
        );
        observations
    }

    pub async fn recover_without_write(
        &self,
        action: MatrixRecoveryAction,
        attestation: bool,
    ) -> MatrixObservation {
        let mut path = (self.fresh)();
        let initial = self.run_path_internal(&mut path).await;
        let outcome = path.recover(action, attestation).await;
        let observation = self.observe(path.upstream(), outcome);
        assert_eq!(
            initial.attempted_writes, observation.attempted_writes,
            "read-only recovery attempted a write"
        );
        assert_eq!(
            initial.landed_writes, observation.landed_writes,
            "read-only recovery changed upstream"
        );
        observation
    }

    pub async fn recover_faulted_without_write(
        &self,
        write_index: usize,
        fault: MatrixFault,
        action: MatrixRecoveryAction,
        attestation: bool,
    ) -> MatrixObservation {
        assert!(write_index > 0, "write indices are one-based");
        let mut path = (self.fresh)();
        let rule =
            path.upstream()
                .script(Some(ANY_WRITE), ".*", write_index - 1, 1, fault.behavior());
        let initial = self.run_path_internal(&mut path).await;
        assert_eq!(1, rule.applied());
        let outcome = path.recover(action, attestation).await;
        let mut observation = self.observe(path.upstream(), outcome);
        observation.fault_applied = true;
        assert_eq!(initial.attempted_writes, observation.attempted_writes);
        assert_eq!(initial.landed_writes, observation.landed_writes);
        observation
    }

    async fn run_path(&self, mut path: P) -> MatrixObservation {
        self.run_path_internal(&mut path).await
    }

    async fn run_path_internal(&self, path: &mut P) -> MatrixObservation {
        let upstream = path.upstream();
        let outcome = path.execute().await;
        let mut observation = self.observe(upstream, outcome);
        observation.fault_applied = false;
        observation
    }

    fn observe(
        &self,
        upstream: FakeIntervalsUpstream,
        outcome: MatrixOutcome,
    ) -> MatrixObservation {
        MatrixObservation {
            outcome,
            attempted_writes: upstream.writes().len(),
            landed_writes: upstream.landed_writes().len(),
            fault_applied: false,
        }
    }
}

pub fn assert_outcome_matches_landed(observation: &MatrixObservation) {
    let accepted = if observation.landed_writes > 0 {
        matches!(
            observation.outcome,
            MatrixOutcome::Succeeded | MatrixOutcome::Uncertain
        )
    } else {
        matches!(
            observation.outcome,
            MatrixOutcome::Failed
                | MatrixOutcome::Blocked
                | MatrixOutcome::Stale
                | MatrixOutcome::Busy
                | MatrixOutcome::Uncertain
        )
    };
    assert!(
        accepted,
        "outcome {:?} does not match {} landed writes",
        observation.outcome, observation.landed_writes
    );
}

/// POSTs are not retried after an unclear outcome until the exact collection is read successfully.
pub struct BlindPostReplayCheck {
    unclear: BTreeSet<String>,
}

impl Default for BlindPostReplayCheck {
    fn default() -> Self {
        Self::new()
    }
}

impl BlindPostReplayCheck {
    pub fn new() -> Self {
        Self {
            unclear: BTreeSet::new(),
        }
    }

    pub fn mark_unclear(&mut self, collection: impl Into<String>) {
        self.unclear.insert(collection.into());
    }

    pub fn mark_successful_get(&mut self, collection: &str) {
        self.unclear.remove(collection);
    }

    pub fn check_post(&self, collection: &str) -> Result<(), MatrixOutcome> {
        if self.unclear.contains(collection) {
            Err(MatrixOutcome::Uncertain)
        } else {
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::sync::{Arc, Mutex};
    use std::task::{Context, Poll, Waker};

    use serde_json::json;

    use super::*;
    use crate::{SyntheticIntervals, UpstreamRequest};

    struct ReferenceCreate {
        upstream: FakeIntervalsUpstream,
        identity: Arc<Mutex<Option<i64>>>,
    }

    impl ReferenceCreate {
        fn new() -> Self {
            Self {
                upstream: FakeIntervalsUpstream::new(),
                identity: Arc::new(Mutex::new(None)),
            }
        }
    }

    impl MatrixWritePath for ReferenceCreate {
        fn upstream(&self) -> FakeIntervalsUpstream {
            self.upstream.clone()
        }

        fn execute(&mut self) -> MatrixFuture<'_, MatrixOutcome> {
            Box::pin(async move {
                let prior_landings = self.upstream.landed_writes().len();
                let response = self.upstream.handle(
                    UpstreamRequest::new(
                        "POST",
                        &format!("/athlete/{}/events", SyntheticIntervals::RUNNER),
                    )
                    .with_credential(&SyntheticIntervals::oauth_credential())
                    .with_body(
                        json!({
                            "category": "HOLIDAY",
                            "name": "Synthetic matrix create",
                            "start_date_local": "2026-12-30"
                        })
                        .to_string(),
                    ),
                );
                match response {
                    Ok(response) if response.is_success() => {
                        if self.upstream.landed_writes().len() > prior_landings {
                            let id = serde_json::from_str::<serde_json::Value>(&response.body)
                                .ok()
                                .and_then(|body| body["id"].as_i64());
                            *self.identity.lock().unwrap() = id;
                            MatrixOutcome::Succeeded
                        } else {
                            MatrixOutcome::Uncertain
                        }
                    }
                    Ok(_) if !self.upstream.landed_writes().is_empty() => MatrixOutcome::Uncertain,
                    Ok(_) => MatrixOutcome::Failed,
                    Err(_) => MatrixOutcome::Uncertain,
                }
            })
        }

        fn recover(
            &mut self,
            action: MatrixRecoveryAction,
            attestation: bool,
        ) -> MatrixFuture<'_, MatrixOutcome> {
            Box::pin(async move {
                match action {
                    MatrixRecoveryAction::Release => {
                        if attestation {
                            MatrixOutcome::Succeeded
                        } else {
                            MatrixOutcome::Blocked
                        }
                    }
                    MatrixRecoveryAction::SendAgain => {
                        if !attestation {
                            MatrixOutcome::Blocked
                        } else {
                            self.execute().await
                        }
                    }
                    MatrixRecoveryAction::Check => {
                        let response = self
                            .upstream
                            .handle(
                                UpstreamRequest::new(
                                    "GET",
                                    &format!("/athlete/{}/events", SyntheticIntervals::RUNNER),
                                )
                                .with_query("oldest", "2026-12-30")
                                .with_query("newest", "2026-12-31")
                                .with_credential(&SyntheticIntervals::oauth_credential()),
                            )
                            .expect("readable collection");
                        if response.is_success()
                            && response
                                .body
                                .contains("\"name\":\"Synthetic matrix create\"")
                        {
                            MatrixOutcome::Succeeded
                        } else {
                            MatrixOutcome::Failed
                        }
                    }
                }
            })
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

    #[test]
    fn a_reference_create_runs_every_fault_with_separate_write_and_landing_counts() {
        let matrix = WriteMatrix::new(ReferenceCreate::new);
        let baseline = block_on(matrix.run());
        assert_eq!(MatrixOutcome::Succeeded, baseline.outcome);
        assert_eq!(1, baseline.attempted_writes);
        assert_eq!(1, baseline.landed_writes);

        let cases = block_on(matrix.run_all_infrastructure_cases());
        assert_eq!(4, cases.len());
        assert_eq!(
            2,
            cases.iter().filter(|case| case.landed_writes > 0).count()
        );
        assert_eq!(
            2,
            cases.iter().filter(|case| case.landed_writes == 0).count()
        );
    }

    #[test]
    fn check_and_release_never_add_writes() {
        let matrix = WriteMatrix::new(ReferenceCreate::new);
        assert_eq!(
            MatrixOutcome::Succeeded,
            block_on(matrix.recover_without_write(MatrixRecoveryAction::Check, false)).outcome
        );
        assert_eq!(
            MatrixOutcome::Blocked,
            block_on(matrix.recover_without_write(MatrixRecoveryAction::Release, false,)).outcome
        );
        assert_eq!(
            MatrixOutcome::Succeeded,
            block_on(matrix.recover_without_write(MatrixRecoveryAction::Release, true,)).outcome
        );
    }

    #[test]
    fn the_exact_collection_must_be_read_before_an_unclear_post() {
        let mut check = BlindPostReplayCheck::new();
        check.mark_unclear("/athlete/synthetic/events");
        assert_eq!(
            Err(MatrixOutcome::Uncertain),
            check.check_post("/athlete/synthetic/events")
        );
        assert!(check.check_post("/athlete/synthetic/folders").is_ok());
        check.mark_successful_get("/athlete/synthetic/folders");
        assert!(check.check_post("/athlete/synthetic/events").is_err());
        check.mark_successful_get("/athlete/synthetic/events");
        assert!(check.check_post("/athlete/synthetic/events").is_ok());
    }

    #[test]
    fn an_unclear_create_is_reconciled_only_by_read_back() {
        let matrix = WriteMatrix::new(ReferenceCreate::new);
        let recovered = block_on(matrix.recover_faulted_without_write(
            1,
            MatrixFault::LandThenDisconnect,
            MatrixRecoveryAction::Check,
            false,
        ));
        assert_eq!(MatrixOutcome::Succeeded, recovered.outcome);
        assert_eq!(1, recovered.attempted_writes);
        assert_eq!(1, recovered.landed_writes);
    }
}
