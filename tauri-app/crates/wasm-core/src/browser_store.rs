//! The browser-only owner store. IndexedDB and Web Locks are host primitives here; all persisted
//! state and intent decoding, semantic validation, and resource overlap decisions run in Rust.

use std::collections::BTreeSet;
use std::future::Future;

use js_sys::{Array, Function, Promise, Reflect};
use runningcoach_data::commissioning::{
    status_from, CommissioningError, CommissioningEvidence, CommissioningProbe,
    CommissioningRegistry, LocalStoreObservation, StoreStatus,
};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::{PreferencesAccess, PreferencesAccessException};
use runningcoach_data::reservation::{Resource, ResourceSet};
use runningcoach_data::stored_state::StoredState;
use serde::{Deserialize, Serialize};
use wasm_bindgen::prelude::*;
use wasm_bindgen_futures::JsFuture;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct StoreMeta {
    schema_version: u32,
    revision: String,
    commissioned: bool,
    history: SafetyHistory,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct SafetyHistory {
    kind: SafetyHistoryKind,
    evidence: CommissioningEvidence,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
enum SafetyHistoryKind {
    #[serde(rename = "unverifiedStart")]
    UnverifiedStart,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DatabaseInspection {
    kind: String,
    meta: Option<String>,
    state: Option<String>,
    #[serde(default)]
    intents: Vec<String>,
}

#[derive(Clone, Debug)]
struct ValidSnapshot {
    meta: StoreMeta,
    state: StoredState<AppPreferences>,
    intents: Vec<PendingIntent>,
}

/// A browser storage or commissioning failure. Messages deliberately contain no raw browser
/// exception, local path, state payload, or credential.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BrowserStoreError {
    message: String,
    lost_or_unreadable: bool,
}

impl BrowserStoreError {
    fn unavailable(message: &str) -> Self {
        Self {
            message: message.to_string(),
            lost_or_unreadable: true,
        }
    }

    fn invalid(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            lost_or_unreadable: true,
        }
    }

    fn stale() -> Self {
        Self {
            message: "browser safety history changed; review the operation again".to_string(),
            lost_or_unreadable: false,
        }
    }

    fn busy() -> Self {
        Self {
            message: "browser write lock is busy".to_string(),
            lost_or_unreadable: false,
        }
    }
}

impl std::fmt::Display for BrowserStoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for BrowserStoreError {}

/// One owner's IndexedDB safety state, scoped access, commissioning probes and read-only journal.
#[wasm_bindgen]
pub struct BrowserOwnerStore {
    owner_id: String,
    database_name: String,
    marker_key: String,
    commissioning: CommissioningRegistry,
}

#[wasm_bindgen]
impl BrowserOwnerStore {
    #[wasm_bindgen(constructor)]
    pub fn new(owner_id: String) -> Result<BrowserOwnerStore, JsValue> {
        if owner_id.trim().is_empty() {
            return Err(error("owner identity is blank"));
        }
        Ok(Self::with_registry(owner_id, CommissioningRegistry::new()))
    }

    #[wasm_bindgen]
    pub async fn status(&self) -> Result<JsValue, JsValue> {
        self.store_status()
            .await
            .and_then(|status| {
                serde_wasm_bindgen::to_value(&status)
                    .map_err(|_| BrowserStoreError::unavailable("could not encode store status"))
            })
            .map_err(export_error)
    }

    #[wasm_bindgen(js_name = commission)]
    pub async fn commission_export(&self, evidence: JsValue) -> Result<JsValue, JsValue> {
        let evidence: CommissioningEvidence = serde_wasm_bindgen::from_value(evidence)
            .map_err(|_| error("a Start new safety history attestation is required"))?;
        self.commission(evidence)
            .await
            .and_then(|status| {
                serde_wasm_bindgen::to_value(&status)
                    .map_err(|_| BrowserStoreError::unavailable("could not encode store status"))
            })
            .map_err(export_error)
    }

    #[wasm_bindgen(js_name = pending)]
    pub async fn pending_export(&self, scope: JsValue) -> Result<JsValue, JsValue> {
        let scope: ResourceSet = serde_wasm_bindgen::from_value(scope)
            .map_err(|_| error("the pending scope is invalid"))?;
        self.pending(&scope)
            .await
            .and_then(|pending| {
                serde_wasm_bindgen::to_value(&pending)
                    .map_err(|_| BrowserStoreError::unavailable("could not encode pending writes"))
            })
            .map_err(export_error)
    }

    #[wasm_bindgen(js_name = loadScoped)]
    pub async fn load_scoped_export(&self, scope: JsValue) -> Result<JsValue, JsValue> {
        let scope: ResourceSet = serde_wasm_bindgen::from_value(scope)
            .map_err(|_| error("the preference scope is invalid"))?;
        self.load_scoped_value(&scope)
            .await
            .and_then(|preferences| {
                serde_wasm_bindgen::to_value(&preferences)
                    .map_err(|_| BrowserStoreError::unavailable("could not encode preferences"))
            })
            .map_err(export_error)
    }
}

impl BrowserOwnerStore {
    pub fn with_registry(owner_id: String, commissioning: CommissioningRegistry) -> Self {
        assert!(!owner_id.trim().is_empty(), "owner identity is not blank");
        Self {
            database_name: format!("rc.owner.{owner_id}"),
            marker_key: format!("rc.owner-seen.{owner_id}"),
            owner_id,
            commissioning,
        }
    }

    pub fn register_operation(
        &mut self,
        operation: impl Into<String>,
        enabled: bool,
    ) -> Result<(), CommissioningError> {
        self.commissioning.register_operation(operation, enabled)
    }

    pub fn register_probe(
        &mut self,
        operation: &str,
        probe: Box<dyn CommissioningProbe>,
    ) -> Result<(), CommissioningError> {
        self.commissioning.register_probe(operation, probe)
    }

    pub async fn commission(
        &self,
        evidence: CommissioningEvidence,
    ) -> Result<StoreStatus, BrowserStoreError> {
        let _lease = self.acquire_locks(&owner_lock_set(&self.owner_id)).await?;
        self.commissioning
            .require_enabled_probes()
            .map_err(commissioning_error)?;
        let artifact_seen = self
            .commissioning
            .probe_all(&self.owner_id)
            .await
            .map_err(commissioning_error)?;
        if artifact_seen {
            return Err(BrowserStoreError::invalid(
                "a write artifact exists; safety history cannot be started",
            ));
        }
        if matches!(self.inspect_database().await?, Inspection::Snapshot(_)) {
            return Err(BrowserStoreError::invalid(
                "browser safety history is already ready",
            ));
        }
        let _ = evidence;
        if !write_owner_marker(&self.marker_key)
            .map_err(|_| BrowserStoreError::unavailable("could not record owner marker"))?
        {
            return Err(BrowserStoreError::unavailable(
                "could not record owner marker",
            ));
        }
        let preferences = AppPreferences {
            owner_athlete_id: Some(self.owner_id.clone()),
            ..Default::default()
        };
        let state = StoredState::new(preferences);
        state
            .validate(&self.owner_id)
            .map_err(|cause| BrowserStoreError::invalid(cause.to_string()))?;
        let state = state
            .encode(false)
            .map_err(|cause| BrowserStoreError::invalid(cause.to_string()))?;
        let meta = StoreMeta {
            schema_version: 1,
            revision: fresh_revision().map_err(|_| {
                BrowserStoreError::unavailable("could not create a storage revision")
            })?,
            commissioned: true,
            history: SafetyHistory {
                kind: SafetyHistoryKind::UnverifiedStart,
                evidence,
            },
        };
        let meta = serde_json::to_string(&meta)
            .map_err(|_| BrowserStoreError::unavailable("could not encode store metadata"))?;
        let promise = reset_owner_database(&self.database_name, &meta, &state).map_err(|_| {
            BrowserStoreError::unavailable("could not create browser safety history")
        })?;
        JsFuture::from(promise).await.map_err(|_| {
            BrowserStoreError::unavailable("could not create browser safety history")
        })?;
        self.store_status().await
    }

    pub async fn store_status(&self) -> Result<StoreStatus, BrowserStoreError> {
        let marker_seen = read_owner_marker(&self.marker_key).unwrap_or(true);
        let inspection = self
            .inspect_database()
            .await
            .unwrap_or(Inspection::Unreadable);
        let local = match inspection {
            Inspection::Missing => LocalStoreObservation::NoLocalTrace,
            Inspection::Unreadable => LocalStoreObservation::LostOrUnreadable,
            Inspection::Snapshot(snapshot) => {
                if snapshot.meta.commissioned {
                    LocalStoreObservation::Ready
                } else {
                    LocalStoreObservation::LostOrUnreadable
                }
            }
        };
        if local == LocalStoreObservation::Ready {
            return Ok(StoreStatus::Ready);
        }
        let artifact_seen = self
            .commissioning
            .probe_all(&self.owner_id)
            .await
            .unwrap_or(true);
        Ok(status_from(local, marker_seen, artifact_seen))
    }

    pub async fn pending(
        &self,
        scope: &ResourceSet,
    ) -> Result<Vec<PendingIntent>, BrowserStoreError> {
        require_scope(scope)?;
        let status = self.store_status().await?;
        match status {
            StoreStatus::Uninitialized => return Ok(Vec::new()),
            StoreStatus::LostOrUnreadable => {
                return Err(BrowserStoreError::unavailable(
                    "browser safety history is lost or unreadable",
                ));
            }
            StoreStatus::Ready => {}
        }
        let snapshot = self.valid_snapshot().await?;
        Ok(snapshot
            .intents
            .into_iter()
            .filter(|intent| resources_conflict(scope, &intent.resources))
            .collect())
    }

    async fn load_scoped_value(
        &self,
        scope: &ResourceSet,
    ) -> Result<AppPreferences, BrowserStoreError> {
        require_scope(scope)?;
        if self.store_status().await? != StoreStatus::Ready {
            return Err(BrowserStoreError::unavailable(
                "browser safety history is not ready",
            ));
        }
        let snapshot = self.valid_snapshot().await?;
        if snapshot
            .intents
            .iter()
            .any(|intent| resources_conflict(scope, &intent.resources))
        {
            return Err(BrowserStoreError::busy());
        }
        Ok(snapshot.state.state)
    }

    async fn valid_snapshot(&self) -> Result<ValidSnapshot, BrowserStoreError> {
        match self.inspect_database().await? {
            Inspection::Snapshot(snapshot) => Ok(snapshot),
            Inspection::Missing => Err(BrowserStoreError::invalid(
                "browser safety history is missing",
            )),
            Inspection::Unreadable => Err(BrowserStoreError::unavailable(
                "browser safety history is unreadable",
            )),
        }
    }

    async fn inspect_database(&self) -> Result<Inspection, BrowserStoreError> {
        let promise = inspect_owner_database(&self.database_name).map_err(|_| {
            BrowserStoreError::unavailable("could not inspect browser safety history")
        })?;
        let value = JsFuture::from(promise).await.map_err(|_| {
            BrowserStoreError::unavailable("could not inspect browser safety history")
        })?;
        let raw: DatabaseInspection = serde_wasm_bindgen::from_value(value)
            .map_err(|_| BrowserStoreError::invalid("browser safety metadata is invalid"))?;
        match raw.kind.as_str() {
            "missing" => Ok(Inspection::Missing),
            "unavailable" => Ok(Inspection::Unreadable),
            "present" => {
                let Some(meta_text) = raw.meta else {
                    return Ok(Inspection::Unreadable);
                };
                let Some(state_text) = raw.state else {
                    return Ok(Inspection::Unreadable);
                };
                let Ok(meta) = serde_json::from_str::<StoreMeta>(&meta_text) else {
                    return Ok(Inspection::Unreadable);
                };
                if meta.schema_version != 1
                    || meta.revision.trim().is_empty()
                    || !meta.commissioned
                    || meta.history.kind != SafetyHistoryKind::UnverifiedStart
                    || meta.history.evidence != CommissioningEvidence::StartNewSafetyHistory
                {
                    return Ok(Inspection::Unreadable);
                }
                let Ok(state) = StoredState::load(&state_text) else {
                    return Ok(Inspection::Unreadable);
                };
                if state.validate(&self.owner_id).is_err() {
                    return Ok(Inspection::Unreadable);
                }
                let Ok(intents) = decode_intents(raw.intents) else {
                    return Ok(Inspection::Unreadable);
                };
                if validate_intent_conflicts(&intents).is_err() {
                    return Ok(Inspection::Unreadable);
                }
                Ok(Inspection::Snapshot(ValidSnapshot {
                    meta,
                    state,
                    intents,
                }))
            }
            _ => Err(BrowserStoreError::invalid(
                "browser safety database reported an invalid state",
            )),
        }
    }

    async fn update_scoped_value(
        &self,
        scope: &ResourceSet,
        transform: &dyn Fn(AppPreferences) -> AppPreferences,
    ) -> Result<AppPreferences, BrowserStoreError> {
        require_scope(scope)?;
        let locks = lock_names(&self.owner_id, scope);
        let _lease = self.acquire_locks(&locks).await?;
        let mut previous = self.load_scoped_value(scope).await?;
        loop {
            let next = transform(previous.clone()).with_away_period_ids();
            if next.owner_athlete_id.as_deref() != Some(&self.owner_id) {
                return Err(BrowserStoreError::invalid(
                    "a scoped preference update cannot change the owner",
                ));
            }
            next_validation(&next, &self.owner_id)?;
            let changed = changed_resources(&previous, &next);
            if !scope_covers(scope, &changed) {
                return Err(BrowserStoreError::invalid(
                    "a scoped preference update changed an undeclared partition",
                ));
            }
            let snapshot = self.valid_snapshot().await?;
            let encoded = StoredState::new(next.clone())
                .encode(false)
                .map_err(|cause| BrowserStoreError::invalid(cause.to_string()))?;
            let revision = fresh_revision().map_err(|_| {
                BrowserStoreError::unavailable("could not create a storage revision")
            })?;
            let scope_value = serde_wasm_bindgen::to_value(scope)
                .map_err(|_| BrowserStoreError::invalid("could not encode the preference scope"))?;
            let owner = self.owner_id.clone();
            let state_validation =
                Closure::wrap(Box::new(move |text: String| -> Result<(), JsValue> {
                    StoredState::load(&text)
                        .and_then(|state| state.validate(&owner))
                        .map_err(|_| error("browser safety state is corrupt"))
                })
                    as Box<dyn FnMut(String) -> Result<(), JsValue>>);
            let scope_for_conflict = scope.clone();
            let meta_validation =
                Closure::wrap(Box::new(move |text: String| -> Result<(), JsValue> {
                    let meta: StoreMeta = serde_json::from_str(&text)
                        .map_err(|_| error("browser safety metadata is corrupt"))?;
                    if meta.schema_version != 1
                        || meta.revision.trim().is_empty()
                        || !meta.commissioned
                        || meta.history.kind != SafetyHistoryKind::UnverifiedStart
                        || meta.history.evidence != CommissioningEvidence::StartNewSafetyHistory
                    {
                        return Err(error("browser safety metadata is not commissioned"));
                    }
                    Ok(())
                })
                    as Box<dyn FnMut(String) -> Result<(), JsValue>>);
            let intent_conflict = Closure::wrap(Box::new(
                move |_scope: JsValue, text: String| -> Result<bool, JsValue> {
                    let intent = PendingIntent::decode(&text)
                        .map_err(|_| error("a pending write is corrupt"))?;
                    validate_intent_resource_overlaps(&intent)
                        .map_err(|_| error("a pending write is corrupt"))?;
                    Ok(resources_conflict(&scope_for_conflict, &intent.resources))
                },
            )
                as Box<dyn FnMut(JsValue, String) -> Result<bool, JsValue>>);
            let promise = replace_owner_state(
                &self.database_name,
                &snapshot.meta.revision,
                &revision,
                &encoded,
                &scope_value,
                meta_validation.as_ref().unchecked_ref(),
                state_validation.as_ref().unchecked_ref(),
                intent_conflict.as_ref().unchecked_ref(),
            )
            .map_err(|_| {
                BrowserStoreError::unavailable("could not update browser safety history")
            })?;
            let result = JsFuture::from(promise)
                .await
                .map_err(|_| BrowserStoreError::unavailable("browser update did not commit"))?;
            let outcome = result.as_string().ok_or_else(|| {
                BrowserStoreError::unavailable("browser update returned no result")
            })?;
            match outcome.as_str() {
                "committed" => return Ok(next),
                "conflict" => return Err(BrowserStoreError::busy()),
                "stale" => {
                    let fresh = self.load_scoped_value(scope).await?;
                    let moved = changed_resources(&previous, &fresh);
                    if resources_conflict(scope, &moved) {
                        return Err(BrowserStoreError::stale());
                    }
                    previous = fresh;
                }
                _ => {
                    return Err(BrowserStoreError::unavailable(
                        "browser update is ambiguous",
                    ))
                }
            }
        }
    }

    async fn acquire_locks(
        &self,
        names: &BTreeSet<String>,
    ) -> Result<LockLease, BrowserStoreError> {
        let js_names = Array::new();
        for name in names {
            js_names.push(&JsValue::from_str(name));
        }
        let names_value = JsValue::from(js_names);
        let promise = acquire_browser_locks(&names_value).map_err(|_| {
            BrowserStoreError::unavailable("cross-tab write locking is unavailable")
        })?;
        let value = JsFuture::from(promise).await.map_err(|_| {
            BrowserStoreError::unavailable("cross-tab write locking is unavailable")
        })?;
        if !Reflect::get(&value, &JsValue::from_str("acquired"))
            .map_err(|_| BrowserStoreError::unavailable("cross-tab lock is invalid"))?
            .as_bool()
            .unwrap_or(false)
        {
            return Err(BrowserStoreError::busy());
        }
        let release = Reflect::get(&value, &JsValue::from_str("release"))
            .map_err(|_| BrowserStoreError::unavailable("cross-tab lock is invalid"))?
            .dyn_into::<Function>()
            .map_err(|_| BrowserStoreError::unavailable("cross-tab lock is invalid"))?;
        Ok(LockLease { release })
    }
}

impl PreferencesAccess for BrowserOwnerStore {
    fn load<'a>(
        &'a self,
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        std::future::ready(Err(PreferencesAccessException::without_cause(
            "unscoped browser preference reads are unavailable",
            false,
        )))
    }

    fn update<'a>(
        &'a self,
        _transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        std::future::ready(Err(PreferencesAccessException::without_cause(
            "unscoped browser preference writes are unavailable",
            false,
        )))
    }

    fn load_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        async move {
            self.load_scoped_value(resources)
                .await
                .map_err(preferences_error)
        }
    }

    fn update_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
        transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        async move {
            self.update_scoped_value(resources, transform)
                .await
                .map_err(preferences_error)
        }
    }
}

struct LockLease {
    release: Function,
}

impl Drop for LockLease {
    fn drop(&mut self) {
        let _ = self.release.call0(&JsValue::UNDEFINED);
    }
}

enum Inspection {
    Missing,
    Unreadable,
    Snapshot(ValidSnapshot),
}

fn decode_intents(raw: Vec<String>) -> Result<Vec<PendingIntent>, BrowserStoreError> {
    raw.into_iter()
        .map(|text| PendingIntent::decode(&text).map_err(|cause| BrowserStoreError::invalid(cause)))
        .collect()
}

fn validate_intent_conflicts(intents: &[PendingIntent]) -> Result<(), BrowserStoreError> {
    let mut ids = BTreeSet::new();
    for (index, intent) in intents.iter().enumerate() {
        validate_intent_resource_overlaps(intent)?;
        if !ids.insert(intent.id.clone()) {
            return Err(BrowserStoreError::invalid(
                "pending intent identities are not distinct",
            ));
        }
        if intents[index + 1..]
            .iter()
            .any(|other| resources_conflict(&intent.resources, &other.resources))
        {
            return Err(BrowserStoreError::invalid("pending intents overlap"));
        }
    }
    Ok(())
}

fn validate_intent_resource_overlaps(intent: &PendingIntent) -> Result<(), BrowserStoreError> {
    let resources: Vec<_> = intent.resources.iter().collect();
    for (index, resource) in resources.iter().enumerate() {
        if resources[index + 1..]
            .iter()
            .any(|other| runningcoach_app::write_reservations::conflicts(resource, other))
        {
            return Err(BrowserStoreError::invalid(
                "pending intent resources overlap",
            ));
        }
    }
    Ok(())
}

fn resources_conflict(left: &ResourceSet, right: &ResourceSet) -> bool {
    left.iter().any(|first| {
        right
            .iter()
            .any(|second| runningcoach_app::write_reservations::conflicts(first, second))
    })
}

fn require_scope(scope: &ResourceSet) -> Result<(), BrowserStoreError> {
    if scope.is_empty() {
        Err(BrowserStoreError::invalid(
            "a browser preference scope is empty",
        ))
    } else {
        Ok(())
    }
}

fn lock_names(owner: &str, resources: &ResourceSet) -> BTreeSet<String> {
    let mut names = owner_lock_set(owner);
    for resource in resources.iter() {
        let athlete = match resource {
            Resource::AthletePrefs { athlete }
            | Resource::Event { athlete, .. }
            | Resource::LinkedEvent { athlete, .. }
            | Resource::EventIntent { athlete, .. }
            | Resource::Threshold { athlete, .. }
            | Resource::AvailabilitySpan { athlete, .. } => Some(athlete),
            _ => None,
        };
        if let Some(athlete) = athlete {
            names.insert(format!("rc:athlete:{athlete}"));
        }
    }
    names
}

fn owner_lock_set(owner: &str) -> BTreeSet<String> {
    BTreeSet::from([format!("rc:owner-library:{owner}")])
}

fn changed_resources(before: &AppPreferences, after: &AppPreferences) -> ResourceSet {
    let mut resources = BTreeSet::new();
    let athlete_ids: BTreeSet<_> = before
        .athletes
        .keys()
        .chain(after.athletes.keys())
        .collect();
    for athlete in athlete_ids {
        if before.athletes.get(athlete) != after.athletes.get(athlete)
            || before.athlete_names.get(athlete) != after.athlete_names.get(athlete)
        {
            resources.insert(Resource::AthletePrefs {
                athlete: athlete.clone(),
            });
        }
    }
    let plan_ids: BTreeSet<_> = before.plans.keys().chain(after.plans.keys()).collect();
    for plan in plan_ids {
        if before.plans.get(plan) != after.plans.get(plan) {
            resources.insert(Resource::PlanPrefs { plan: plan.clone() });
        }
    }
    if before.display != after.display {
        resources.insert(Resource::DisplayPrefs);
    }
    let unrelated_before = AppPreferences {
        athletes: after.athletes.clone(),
        athlete_names: after.athlete_names.clone(),
        plans: after.plans.clone(),
        display: after.display.clone(),
        ..before.clone()
    };
    if unrelated_before != *after {
        resources.insert(Resource::Exclusive);
    }
    ResourceSet::new(resources)
}

fn scope_covers(scope: &ResourceSet, changed: &ResourceSet) -> bool {
    changed
        .iter()
        .all(|resource| scope.contains(&Resource::Exclusive) || scope.contains(resource))
}

fn next_validation(state: &AppPreferences, owner: &str) -> Result<(), BrowserStoreError> {
    StoredState::new(state.clone())
        .validate(owner)
        .map_err(|cause| BrowserStoreError::invalid(cause.to_string()))
}

fn commissioning_error(error: CommissioningError) -> BrowserStoreError {
    BrowserStoreError::invalid(error.message)
}

fn preferences_error(error: BrowserStoreError) -> PreferencesAccessException {
    PreferencesAccessException::new(
        error.message.clone(),
        Some(Box::new(error.clone())),
        error.lost_or_unreadable,
    )
}

fn export_error(error: BrowserStoreError) -> JsValue {
    JsValue::from_str(&error.message)
}

fn error(message: &str) -> JsValue {
    JsValue::from_str(message)
}

fn fresh_revision() -> Result<String, JsValue> {
    new_storage_revision()
}

#[wasm_bindgen(inline_js = r#"
export function readOwnerMarker(key) {
  try {
    return globalThis.localStorage.getItem(key) !== null;
  } catch (_) {
    throw new Error("browser marker unavailable");
  }
}

export function writeOwnerMarker(key) {
  try {
    globalThis.localStorage.setItem(key, "1");
    return globalThis.localStorage.getItem(key) === "1";
  } catch (_) {
    throw new Error("browser marker unavailable");
  }
}

export function newStorageRevision() {
  if (!globalThis.crypto || typeof globalThis.crypto.randomUUID !== "function") {
    throw new Error("browser randomness unavailable");
  }
  return globalThis.crypto.randomUUID();
}

export function acquireBrowserLocks(names) {
  if (!globalThis.navigator || !navigator.locks || typeof navigator.locks.request !== "function") {
    return Promise.reject(new Error("Web Locks unavailable"));
  }
  const acquireOne = name => new Promise((resolve, reject) => {
    navigator.locks.request(name, {mode: "exclusive", ifAvailable: true}, lock => {
      if (!lock) {
        resolve(null);
        return;
      }
      let release;
      const held = new Promise(done => { release = done; });
      resolve(release);
      return held;
    }).catch(reject);
  });
  return (async () => {
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const releases = [];
      try {
        for (const name of names) {
          const release = await acquireOne(name);
          if (!release) {
            releases.reverse().forEach(done => done());
            await Promise.resolve();
            break;
          }
          releases.push(release);
        }
        if (releases.length === names.length) {
          return {
            acquired: true,
            release: () => releases.reverse().forEach(done => done())
          };
        }
      } catch (cause) {
        releases.reverse().forEach(done => done());
        throw cause;
      }
    }
    return {acquired: false};
  })();
}

export function inspectOwnerDatabase(name) {
  if (!globalThis.indexedDB) return Promise.resolve({kind: "unavailable"});
  return new Promise(resolve => {
    let absent = false;
    let settled = false;
    const request = indexedDB.open(name, 1);
    const finish = value => {
      if (!settled) {
        settled = true;
        resolve(value);
      }
    };
    request.onupgradeneeded = () => {
      absent = true;
      request.transaction.abort();
    };
    request.onerror = () => finish(absent ? {kind: "missing"} : {kind: "unavailable"});
    request.onblocked = () => finish({kind: "unavailable"});
    request.onsuccess = () => {
      const db = request.result;
      db.onversionchange = () => db.close();
      if (settled) {
        db.close();
        return;
      }
      try {
        if (!db.objectStoreNames.contains("meta") ||
            !db.objectStoreNames.contains("state") ||
            !db.objectStoreNames.contains("intents")) {
          db.close();
          finish({kind: "unavailable"});
          return;
        }
        const tx = db.transaction(["meta", "state", "intents"], "readonly");
        const metaRead = tx.objectStore("meta").get("current");
        const stateRead = tx.objectStore("state").get("preferences");
        const intentsRead = tx.objectStore("intents").getAll();
        tx.oncomplete = () => {
          db.close();
          try {
            finish({
              kind: "present",
              meta: metaRead.result === undefined ? null : JSON.stringify(metaRead.result),
              state: stateRead.result === undefined ? null : stateRead.result,
              intents: intentsRead.result
            });
          } catch (_) {
            finish({kind: "unavailable"});
          }
        };
        tx.onerror = () => {
          db.close();
          finish({kind: "unavailable"});
        };
        tx.onabort = () => {
          db.close();
          finish({kind: "unavailable"});
        };
      } catch (_) {
        db.close();
        finish({kind: "unavailable"});
      }
    };
  });
}

export function resetOwnerDatabase(name, meta, state) {
  if (!globalThis.indexedDB) return Promise.reject(new Error("IndexedDB unavailable"));
  const deletion = new Promise((resolve, reject) => {
    const request = indexedDB.deleteDatabase(name);
    request.onsuccess = () => resolve();
    request.onerror = () => reject(new Error("browser database cannot be reset"));
    request.onblocked = () => reject(new Error("browser database reset is blocked"));
  });
  return deletion.then(() => new Promise((resolve, reject) => {
    const request = indexedDB.open(name, 1);
    request.onupgradeneeded = () => {
      const db = request.result;
      db.createObjectStore("meta");
      db.createObjectStore("state");
      db.createObjectStore("intents");
    };
    request.onerror = () => reject(new Error("browser database cannot be opened"));
    request.onblocked = () => reject(new Error("browser database open is blocked"));
    request.onsuccess = () => {
      const db = request.result;
      db.onversionchange = () => db.close();
      try {
        const tx = db.transaction(["meta", "state", "intents"], "readwrite");
        tx.objectStore("meta").put(JSON.parse(meta), "current");
        tx.objectStore("state").put(state, "preferences");
        tx.oncomplete = () => {
          db.close();
          resolve(true);
        };
        tx.onerror = () => {
          db.close();
          reject(new Error("browser database commit failed"));
        };
        tx.onabort = () => {
          db.close();
          reject(new Error("browser database commit aborted"));
        };
      } catch (_) {
        db.close();
        reject(new Error("browser database transaction failed"));
      }
    };
  }));
}

export function replaceOwnerState(
  name, expectedRevision, nextRevision, nextState, scope, validateMeta, validateState,
  intentConflicts
) {
  if (!globalThis.indexedDB) return Promise.reject(new Error("IndexedDB unavailable"));
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(name, 1);
    request.onupgradeneeded = () => request.transaction.abort();
    request.onerror = () => reject(new Error("browser database cannot be opened"));
    request.onblocked = () => reject(new Error("browser database open is blocked"));
    request.onsuccess = () => {
      const db = request.result;
      db.onversionchange = () => db.close();
      let result = "committed";
      try {
        const tx = db.transaction(["meta", "state", "intents"], "readwrite");
        const metaRead = tx.objectStore("meta").get("current");
        const stateRead = tx.objectStore("state").get("preferences");
        const intentsRead = tx.objectStore("intents").getAll();
        let ready = 0;
        const read = () => {
          ready += 1;
          if (ready !== 3) return;
          try {
            const meta = metaRead.result;
            const state = stateRead.result;
            if (!meta || typeof meta.revision !== "string" || typeof state !== "string") {
              throw new Error("browser safety state is invalid");
            }
            validateMeta(JSON.stringify(meta));
            validateState(state);
            const intents = intentsRead.result;
            if (!Array.isArray(intents) ||
                intents.some(intent => typeof intent !== "string" || intentConflicts(scope, intent))) {
              result = "conflict";
            } else if (meta.revision !== expectedRevision) {
              result = "stale";
            } else {
              tx.objectStore("state").put(nextState, "preferences");
              tx.objectStore("meta").put({...meta, revision: nextRevision}, "current");
            }
          } catch (cause) {
            tx.abort();
            reject(cause);
          }
        };
        metaRead.onsuccess = read;
        stateRead.onsuccess = read;
        intentsRead.onsuccess = read;
        tx.oncomplete = () => {
          db.close();
          resolve(result);
        };
        tx.onerror = () => {
          db.close();
          reject(new Error("browser update aborted"));
        };
        tx.onabort = () => {
          db.close();
          reject(new Error("browser update aborted"));
        };
      } catch (_) {
        db.close();
        reject(new Error("browser update transaction failed"));
      }
    };
  });
}
"#)]
extern "C" {
    #[wasm_bindgen(js_name = readOwnerMarker, catch)]
    fn read_owner_marker(key: &str) -> Result<bool, JsValue>;

    #[wasm_bindgen(js_name = writeOwnerMarker, catch)]
    fn write_owner_marker(key: &str) -> Result<bool, JsValue>;

    #[wasm_bindgen(js_name = newStorageRevision, catch)]
    fn new_storage_revision() -> Result<String, JsValue>;

    #[wasm_bindgen(js_name = acquireBrowserLocks, catch)]
    fn acquire_browser_locks(names: &JsValue) -> Result<Promise, JsValue>;

    #[wasm_bindgen(js_name = inspectOwnerDatabase, catch)]
    fn inspect_owner_database(name: &str) -> Result<Promise, JsValue>;

    #[wasm_bindgen(js_name = resetOwnerDatabase, catch)]
    fn reset_owner_database(name: &str, meta: &str, state: &str) -> Result<Promise, JsValue>;

    #[wasm_bindgen(js_name = replaceOwnerState, catch)]
    fn replace_owner_state(
        name: &str,
        expected_revision: &str,
        next_revision: &str,
        next_state: &str,
        scope: &JsValue,
        validate_meta: &Function,
        validate_state: &Function,
        intent_conflicts: &Function,
    ) -> Result<Promise, JsValue>;
}

#[cfg(all(test, target_arch = "wasm32", feature = "browser-tests"))]
mod browser_tests {
    use runningcoach_data::commissioning::{ProbeResult, StoreStatus};
    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::pending_intent::{PendingIntent, CURRENT_INTENT_SCHEMA};
    use runningcoach_data::reservation::Resource;
    use serde_json::json;
    use wasm_bindgen_test::*;

    use super::*;

    wasm_bindgen_test_configure!(run_in_browser);

    struct FakeProbe(ProbeResult);

    impl CommissioningProbe for FakeProbe {
        fn probe<'a>(
            &'a self,
            _owner_id: &'a str,
        ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>> {
            Box::pin(std::future::ready(Ok(self.0)))
        }
    }

    fn owner(label: &str) -> String {
        format!("synthetic-{label}-{}", fresh_revision().expect("revision"))
    }

    async fn cleanup(owner: &str) {
        let store = BrowserOwnerStore::new(owner.to_string()).expect("store");
        let promise = delete_owner_database(&store.database_name).expect("delete request");
        let _ = JsFuture::from(promise).await;
        let _ = clear_owner_marker(&store.marker_key);
    }

    #[wasm_bindgen_test]
    async fn an_uninitialized_store_commissions_once_and_durably_loads_preferences() {
        let owner = owner("commission");
        cleanup(&owner).await;
        let store = BrowserOwnerStore::new(owner.clone()).expect("store");
        assert_eq!(
            StoreStatus::Uninitialized,
            store.store_status().await.unwrap()
        );
        let scope = ResourceSet::new([Resource::DisplayPrefs]);
        assert!(store.pending(&scope).await.unwrap().is_empty());
        assert_eq!(
            StoreStatus::Ready,
            store
                .commission(CommissioningEvidence::StartNewSafetyHistory)
                .await
                .unwrap()
        );
        assert!(read_owner_marker(&store.marker_key).unwrap());
        store
            .update_scoped(&scope, &|preferences| AppPreferences {
                display: runningcoach_data::preference_records::DisplayPrefs {
                    theme: "DARK".to_string(),
                    ..preferences.display
                },
                ..preferences
            })
            .await
            .expect("scoped update");
        let reopened = BrowserOwnerStore::new(owner.clone()).expect("reopened");
        assert_eq!(
            "DARK",
            reopened
                .load_scoped_value(&scope)
                .await
                .expect("reload")
                .display
                .theme
        );
        assert!(store
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .is_err());
        cleanup(&owner).await;
    }

    #[wasm_bindgen_test]
    async fn enabled_operations_require_probes_and_probe_artifacts_block_commissioning() {
        let owner = owner("probe");
        cleanup(&owner).await;
        let mut missing = BrowserOwnerStore::new(owner.clone()).expect("store");
        missing.register_operation("plan", true).expect("operation");
        assert!(missing
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .is_err());
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            missing.store_status().await.unwrap()
        );

        let mut artifact = BrowserOwnerStore::new(owner.clone()).expect("store");
        artifact
            .register_operation("span", true)
            .expect("operation");
        artifact
            .register_probe("span", Box::new(FakeProbe(ProbeResult::ArtifactFound)))
            .expect("probe");
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            artifact.store_status().await.unwrap()
        );
        assert!(artifact
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .is_err());
        assert!(!read_owner_marker(&artifact.marker_key).unwrap());
        cleanup(&owner).await;
    }

    #[wasm_bindgen_test]
    async fn pending_is_read_only_validated_and_filtered_by_typed_scope() {
        let owner = owner("pending");
        cleanup(&owner).await;
        let store = BrowserOwnerStore::new(owner.clone()).expect("store");
        store
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .expect("commission");
        let intent = PendingIntent {
            schema_version: CURRENT_INTENT_SCHEMA,
            id: "intent-1".to_string(),
            operation: "plan".to_string(),
            details: json!({"schemaVersion": 1, "folderId": 7}),
            resources: ResourceSet::new([Resource::Plan {
                owner: owner.clone(),
                folder: 7,
            }]),
        };
        let encoded = serde_json::to_string(&intent).expect("intent");
        JsFuture::from(put_owner_intent(&store.database_name, "intent-1", &encoded).unwrap())
            .await
            .expect("put intent");
        assert_eq!(
            vec![intent.clone()],
            store
                .pending(&ResourceSet::new([Resource::Exclusive]))
                .await
                .expect("pending")
        );
        assert!(store
            .pending(&ResourceSet::new([Resource::Plan { owner, folder: 8 }]))
            .await
            .unwrap()
            .is_empty());
        let display = ResourceSet::new([Resource::DisplayPrefs]);
        store
            .update_scoped(&display, &|preferences| AppPreferences {
                display: runningcoach_data::preference_records::DisplayPrefs {
                    units: Some("MILES".to_string()),
                    ..preferences.display
                },
                ..preferences
            })
            .await
            .expect("independent scoped update");
        assert!(store.load_scoped_value(&intent.resources).await.is_err());
        cleanup(&store.owner_id).await;
    }

    #[wasm_bindgen_test]
    async fn an_exact_revision_is_compared_and_set_in_one_indexeddb_transaction() {
        let owner = owner("cas");
        cleanup(&owner).await;
        let store = BrowserOwnerStore::new(owner.clone()).expect("store");
        store
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .expect("commission");
        let snapshot = store.valid_snapshot().await.expect("snapshot");
        let mut next = snapshot.state.clone();
        next.state.display.theme = "DARK".to_string();
        let encoded = next.encode(false).expect("encode");
        let revision = fresh_revision().expect("revision");
        let scope = ResourceSet::new([Resource::DisplayPrefs]);
        let scope_value = serde_wasm_bindgen::to_value(&scope).expect("scope");
        let meta_validation =
            Closure::wrap(
                Box::new(move |_meta: String| -> Result<(), JsValue> { Ok(()) })
                    as Box<dyn FnMut(String) -> Result<(), JsValue>>,
            );
        let state_validation = Closure::wrap(Box::new(
            move |_state: String| -> Result<(), JsValue> { Ok(()) },
        )
            as Box<dyn FnMut(String) -> Result<(), JsValue>>);
        let intent_conflict = Closure::wrap(Box::new(
            move |_scope: JsValue, _intent: String| -> Result<bool, JsValue> { Ok(false) },
        )
            as Box<dyn FnMut(JsValue, String) -> Result<bool, JsValue>>);
        for expected in [
            ("committed", snapshot.meta.revision.clone()),
            ("stale", snapshot.meta.revision),
        ] {
            let result = JsFuture::from(
                replace_owner_state(
                    &store.database_name,
                    &expected.1,
                    &revision,
                    &encoded,
                    &scope_value,
                    meta_validation.as_ref().unchecked_ref(),
                    state_validation.as_ref().unchecked_ref(),
                    intent_conflict.as_ref().unchecked_ref(),
                )
                .expect("replace"),
            )
            .await
            .expect("result");
            assert_eq!(expected.0, result.as_string().unwrap());
        }
        cleanup(&owner).await;
    }

    #[wasm_bindgen_test]
    async fn the_owner_lock_is_non_waiting_across_browsing_contexts_and_releases_on_drop() {
        let owner = owner("lock");
        let store = BrowserOwnerStore::new(owner).expect("store");
        let names = owner_lock_set(&store.owner_id);
        let lease = store.acquire_locks(&names).await.expect("lock");
        assert!(
            !JsFuture::from(try_owner_lock_in_iframe(names.first().unwrap()).expect("iframe"))
                .await
                .unwrap()
                .as_bool()
                .unwrap()
        );
        drop(lease);
        assert!(
            JsFuture::from(try_owner_lock_in_iframe(names.first().unwrap()).expect("iframe"))
                .await
                .unwrap()
                .as_bool()
                .unwrap()
        );
    }

    #[wasm_bindgen_test]
    async fn the_marker_is_written_before_a_blocked_database_reset() {
        let owner = owner("marker");
        cleanup(&owner).await;
        let store = BrowserOwnerStore::new(owner.clone()).expect("store");
        let held = JsFuture::from(hold_uncommissioned_database(&store.database_name).unwrap())
            .await
            .expect("held database");
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            store.store_status().await.unwrap()
        );
        assert!(store
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .is_err());
        assert!(read_owner_marker(&store.marker_key).unwrap());
        let release = Reflect::get(&held, &JsValue::from_str("release"))
            .unwrap()
            .dyn_into::<Function>()
            .unwrap();
        release.call0(&JsValue::UNDEFINED).expect("release");
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            store.store_status().await.unwrap()
        );
        cleanup(&owner).await;
    }

    #[wasm_bindgen_test]
    async fn corrupt_or_newer_database_records_are_lost_not_uninitialized() {
        let owner = owner("corrupt");
        cleanup(&owner).await;
        let store = BrowserOwnerStore::new(owner.clone()).expect("store");
        store
            .commission(CommissioningEvidence::StartNewSafetyHistory)
            .await
            .expect("commission");
        JsFuture::from(corrupt_owner_metadata(&store.database_name).unwrap())
            .await
            .expect("corrupt");
        assert_eq!(
            StoreStatus::LostOrUnreadable,
            store.store_status().await.unwrap()
        );
        cleanup(&owner).await;
    }

    #[wasm_bindgen(inline_js = r#"
      export function deleteOwnerDatabase(name) {
        if (!globalThis.indexedDB) return Promise.reject(new Error("missing IndexedDB"));
        return new Promise((resolve, reject) => {
          const request = indexedDB.deleteDatabase(name);
          request.onsuccess = () => resolve(true);
          request.onerror = () => reject(new Error("delete failed"));
          request.onblocked = () => reject(new Error("delete blocked"));
        });
      }
      export function clearOwnerMarker(key) {
        localStorage.removeItem(key);
        return true;
      }
      export function putOwnerIntent(name, id, intent) {
        return new Promise((resolve, reject) => {
          const request = indexedDB.open(name, 1);
          request.onerror = () => reject(new Error("open failed"));
          request.onupgradeneeded = () => request.transaction.abort();
          request.onsuccess = () => {
            const db = request.result;
            const tx = db.transaction("intents", "readwrite");
            tx.objectStore("intents").put(intent, id);
            tx.oncomplete = () => { db.close(); resolve(true); };
            tx.onerror = () => { db.close(); reject(new Error("put failed")); };
            tx.onabort = () => { db.close(); reject(new Error("put aborted")); };
          };
        });
      }
      export function tryOwnerLockInIframe(name) {
        const frame = document.createElement("iframe");
        document.body.appendChild(frame);
        return frame.contentWindow.navigator.locks.request(
          name, {mode: "exclusive", ifAvailable: true}, lock => !!lock
        ).finally(() => frame.remove());
      }
      export function holdUncommissionedDatabase(name) {
        return new Promise((resolve, reject) => {
          const request = indexedDB.open(name, 1);
          request.onerror = () => reject(new Error("open failed"));
          request.onupgradeneeded = () => {
            request.result.createObjectStore("meta");
            request.result.createObjectStore("state");
            request.result.createObjectStore("intents");
          };
          request.onsuccess = () => resolve({release: () => request.result.close()});
        });
      }
      export function corruptOwnerMetadata(name) {
        return new Promise((resolve, reject) => {
          const request = indexedDB.open(name, 1);
          request.onerror = () => reject(new Error("open failed"));
          request.onupgradeneeded = () => request.transaction.abort();
          request.onsuccess = () => {
            const db = request.result;
            const tx = db.transaction("meta", "readwrite");
            tx.objectStore("meta").put({schemaVersion: 99, revision: "future"}, "current");
            tx.oncomplete = () => { db.close(); resolve(true); };
            tx.onerror = () => { db.close(); reject(new Error("corrupt failed")); };
          };
        });
      }
    "#)]
    extern "C" {
        #[wasm_bindgen(js_name = deleteOwnerDatabase, catch)]
        fn delete_owner_database(name: &str) -> Result<Promise, JsValue>;
        #[wasm_bindgen(js_name = clearOwnerMarker, catch)]
        fn clear_owner_marker(key: &str) -> Result<bool, JsValue>;
        #[wasm_bindgen(js_name = putOwnerIntent, catch)]
        fn put_owner_intent(name: &str, id: &str, intent: &str) -> Result<Promise, JsValue>;
        #[wasm_bindgen(js_name = tryOwnerLockInIframe, catch)]
        fn try_owner_lock_in_iframe(name: &str) -> Result<Promise, JsValue>;
        #[wasm_bindgen(js_name = holdUncommissionedDatabase, catch)]
        fn hold_uncommissioned_database(name: &str) -> Result<Promise, JsValue>;
        #[wasm_bindgen(js_name = corruptOwnerMetadata, catch)]
        fn corrupt_owner_metadata(name: &str) -> Result<Promise, JsValue>;
    }
}
