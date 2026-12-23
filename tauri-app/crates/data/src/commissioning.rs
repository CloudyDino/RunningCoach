//! Store readiness and the read-only probes required before browser safety history is created.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::maybe_send::{BoxFuture, MaybeSend, MaybeSync};

/// The browser safety store's externally visible readiness.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum StoreStatus {
    Ready,
    LostOrUnreadable,
    Uninitialized,
}

/// The local evidence a browser storage adapter observed without consulting probes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LocalStoreObservation {
    Ready,
    LostOrUnreadable,
    NoLocalTrace,
}

/// Combines local browser evidence with the commissioning probes. The ordering is intentional:
/// a valid commissioned store is authoritative; otherwise any local trace or discovered
/// upstream artifact is lost/unreadable; only complete absence is uninitialized.
pub fn status_from(
    local: LocalStoreObservation,
    marker_seen: bool,
    artifact_seen: bool,
) -> StoreStatus {
    match local {
        LocalStoreObservation::Ready => StoreStatus::Ready,
        LocalStoreObservation::LostOrUnreadable => StoreStatus::LostOrUnreadable,
        LocalStoreObservation::NoLocalTrace if marker_seen || artifact_seen => {
            StoreStatus::LostOrUnreadable
        }
        LocalStoreObservation::NoLocalTrace => StoreStatus::Uninitialized,
    }
}

/// Whether an enabled operation found a new-app artifact that may represent prior writes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProbeResult {
    NoArtifact,
    ArtifactFound,
}

/// A read-only probe owned by the writing operation that it protects.
pub trait CommissioningProbe: MaybeSend + MaybeSync {
    /// Runs the read-only probe for `owner_id`.
    fn probe<'a>(
        &'a self,
        owner_id: &'a str,
    ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>>;
}

/// The single attested path allowed to create a new browser safety history.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum CommissioningEvidence {
    StartNewSafetyHistory,
}

/// Why commissioning or a probe could not be completed safely.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CommissioningError {
    pub message: String,
}

impl CommissioningError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
        }
    }
}

impl std::fmt::Display for CommissioningError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for CommissioningError {}

struct Operation {
    enabled: bool,
    probe: Option<Box<dyn CommissioningProbe>>,
}

/// Enabled writing operations and their mandatory read-only probes.
#[derive(Default)]
pub struct CommissioningRegistry {
    operations: BTreeMap<String, Operation>,
}

impl CommissioningRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers an operation. An enabled operation cannot be commissioned until its probe is
    /// registered by the operation's owner.
    pub fn register_operation(
        &mut self,
        operation: impl Into<String>,
        enabled: bool,
    ) -> Result<(), CommissioningError> {
        let operation = operation.into();
        require_name(&operation)?;
        if self.operations.contains_key(&operation) {
            return Err(CommissioningError::new(format!(
                "commissioning operation {operation} is already registered"
            )));
        }
        self.operations.insert(
            operation,
            Operation {
                enabled,
                probe: None,
            },
        );
        Ok(())
    }

    /// Registers the read-only probe for an operation already in the registry.
    pub fn register_probe(
        &mut self,
        operation: &str,
        probe: Box<dyn CommissioningProbe>,
    ) -> Result<(), CommissioningError> {
        let registered = self.operations.get_mut(operation).ok_or_else(|| {
            CommissioningError::new(format!(
                "commissioning operation {operation} is not registered"
            ))
        })?;
        if registered.probe.is_some() {
            return Err(CommissioningError::new(format!(
                "commissioning probe for {operation} is already registered"
            )));
        }
        registered.probe = Some(probe);
        Ok(())
    }

    /// Re-runs every enabled operation's probe. A missing probe fails closed.
    pub async fn probe_all(&self, owner_id: &str) -> Result<bool, CommissioningError> {
        if owner_id.trim().is_empty() {
            return Err(CommissioningError::new("owner identity is blank"));
        }
        self.require_enabled_probes()?;
        let mut artifact_seen = false;
        let mut first_error = None;
        for (operation, registration) in &self.operations {
            if !registration.enabled {
                continue;
            }
            let probe = registration.probe.as_deref().ok_or_else(|| {
                CommissioningError::new(format!(
                    "enabled writing operation {operation} has no commissioning probe"
                ))
            })?;
            match probe.probe(owner_id).await {
                Ok(ProbeResult::ArtifactFound) => artifact_seen = true,
                Ok(ProbeResult::NoArtifact) => {}
                Err(error) => {
                    if first_error.is_none() {
                        first_error = Some(error);
                    }
                }
            }
        }
        match first_error {
            Some(error) => Err(error),
            None => Ok(artifact_seen),
        }
    }

    pub fn require_enabled_probes(&self) -> Result<(), CommissioningError> {
        if let Some(operation) = self.operations.iter().find_map(|(name, registration)| {
            (registration.enabled && registration.probe.is_none()).then_some(name)
        }) {
            return Err(CommissioningError::new(format!(
                "enabled writing operation {operation} has no commissioning probe"
            )));
        }
        Ok(())
    }
}

fn require_name(name: &str) -> Result<(), CommissioningError> {
    if name.trim().is_empty() {
        Err(CommissioningError::new(
            "commissioning operation identity is blank",
        ))
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    };

    use super::*;

    struct FakeProbe(ProbeResult);

    impl CommissioningProbe for FakeProbe {
        fn probe<'a>(
            &'a self,
            _owner_id: &'a str,
        ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>> {
            Box::pin(std::future::ready(Ok(self.0)))
        }
    }

    struct CountingProbe(Arc<AtomicUsize>, ProbeResult);

    impl CommissioningProbe for CountingProbe {
        fn probe<'a>(
            &'a self,
            _owner_id: &'a str,
        ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>> {
            self.0.fetch_add(1, Ordering::Relaxed);
            Box::pin(std::future::ready(Ok(self.1)))
        }
    }

    #[test]
    fn status_precedence_is_ready_then_lost_then_uninitialized() {
        assert_eq!(
            StoreStatus::Ready,
            status_from(LocalStoreObservation::Ready, true, true)
        );
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            status_from(LocalStoreObservation::LostOrUnreadable, false, false)
        );
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            status_from(LocalStoreObservation::NoLocalTrace, true, false)
        );
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            status_from(LocalStoreObservation::NoLocalTrace, false, true)
        );
        assert_eq!(
            StoreStatus::Uninitialized,
            status_from(LocalStoreObservation::NoLocalTrace, false, false)
        );
    }

    #[test]
    fn an_enabled_operation_requires_its_probe() {
        let mut registry = CommissioningRegistry::new();
        registry
            .register_operation("plan", true)
            .expect("register operation");
        assert!(registry.require_enabled_probes().is_err());
        registry
            .register_probe("plan", Box::new(FakeProbe(ProbeResult::NoArtifact)))
            .expect("register probe");
        assert!(registry.require_enabled_probes().is_ok());
    }

    #[test]
    fn disabled_operations_do_not_block_commissioning() {
        let mut registry = CommissioningRegistry::new();
        registry
            .register_operation("calendar", false)
            .expect("register operation");
        assert!(registry.require_enabled_probes().is_ok());
    }

    #[test]
    fn probes_report_any_discovered_artifact() {
        let calls = Arc::new(AtomicUsize::new(0));
        let mut registry = CommissioningRegistry::new();
        registry
            .register_operation("plan", true)
            .expect("register operation");
        registry
            .register_probe(
                "plan",
                Box::new(CountingProbe(calls.clone(), ProbeResult::ArtifactFound)),
            )
            .expect("register probe");
        registry
            .register_operation("span", true)
            .expect("register operation");
        registry
            .register_probe(
                "span",
                Box::new(CountingProbe(calls.clone(), ProbeResult::NoArtifact)),
            )
            .expect("register probe");
        let result = registry.probe_all("owner");
        let mut future = std::pin::pin!(result);
        let mut context = std::task::Context::from_waker(std::task::Waker::noop());
        assert_eq!(
            std::task::Poll::Ready(Ok(true)),
            future.as_mut().poll(&mut context)
        );
        assert_eq!(2, calls.load(Ordering::Relaxed));
    }
}
