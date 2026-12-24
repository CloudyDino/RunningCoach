//! Durable, operation-owned details for a browser Plan create/apply write.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::pending_intent::PendingIntent;
use runningcoach_data::preference_records::{AppPreferences, PlanRecord};
use runningcoach_data::reservation::{Resource, ResourceSet};
use serde::{Deserialize, Serialize};

use crate::plan_writer::CreateResult;
use crate::write_reservations;

pub const PLAN_WRITE_OPERATION: &str = "plan-write";
pub const PLAN_WRITE_DETAIL_SCHEMA: u32 = 1;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingPlanWorkout {
    pub day: i32,
    pub date: NaiveDate,
    pub name: String,
    pub description: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum PlanWriteStep {
    Folder,
    FolderDetails,
    Workout,
    Apply,
    Record,
    Remove,
    Verify,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PendingPlanProgress {
    pub folder_id: Option<i64>,
    pub folder_details_written: bool,
    pub workout_ids: Vec<i64>,
    pub applied: bool,
    pub to_remove: Option<Vec<i64>>,
    pub remove_from: Option<NaiveDate>,
    pub removed: Vec<i64>,
    pub kept_passed: Vec<i64>,
    pub kept_no_zone: Vec<i64>,
    pub kept_notice: Option<String>,
    pub sent: bool,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PendingPlanWriteV1 {
    pub schema_version: u32,
    pub id: String,
    pub owner_id: String,
    pub athlete_id: String,
    pub selection_epoch: i64,
    pub draft_revision: u64,
    pub folder_name: String,
    pub folder_start: NaiveDate,
    pub start_date: NaiveDate,
    pub apply: bool,
    pub method: String,
    pub race_date: Option<NaiveDate>,
    pub confirmed_plan: Option<i64>,
    pub confirmed_events: Vec<i64>,
    pub confirmed_event_dates: BTreeMap<i64, NaiveDate>,
    pub replacement_start_date: Option<NaiveDate>,
    pub workouts: Vec<PendingPlanWorkout>,
    pub record: PlanRecord,
    pub starting_ctl: Option<i32>,
    pub starting_atl: Option<i32>,
    #[serde(default)]
    pub progress: PendingPlanProgress,
}

impl PendingPlanWriteV1 {
    pub fn step(&self) -> PlanWriteStep {
        if self.progress.folder_id.is_none() {
            PlanWriteStep::Folder
        } else if !self.progress.folder_details_written {
            PlanWriteStep::FolderDetails
        } else if self.progress.workout_ids.len() < self.workouts.len() {
            PlanWriteStep::Workout
        } else if self.apply && !self.progress.applied {
            PlanWriteStep::Apply
        } else if self.progress.to_remove.is_none() {
            PlanWriteStep::Record
        } else if self.progress.to_remove.as_ref().is_some_and(|to_remove| {
            to_remove
                .iter()
                .any(|event| !self.progress.removed.contains(event))
        }) {
            PlanWriteStep::Remove
        } else {
            PlanWriteStep::Verify
        }
    }

    pub fn never_sent(&self) -> bool {
        self.progress.folder_id.is_none() && !self.progress.sent
    }

    pub fn removal_notice(&self) -> Option<String> {
        let mut notes = Vec::new();
        if let Some(notice) = &self.progress.kept_notice {
            notes.push(notice.clone());
        }
        if !self.progress.kept_passed.is_empty() {
            notes.push(format!(
                "{} old workouts were kept because their day has passed or they were run since the plan was applied.",
                self.progress.kept_passed.len()
            ));
        }
        if !self.progress.kept_no_zone.is_empty() {
            notes.push(format!(
                "{} old workouts weren't deleted because the athlete's time zone is unknown; remove them in intervals.icu.",
                self.progress.kept_no_zone.len()
            ));
        }
        (!notes.is_empty()).then(|| notes.join(" "))
    }

    pub fn resources(&self) -> ResourceSet {
        let mut resources = vec![
            write_reservations::event_intent(&self.athlete_id, &self.id),
            write_reservations::event_intent(
                &self.owner_id,
                &format!("plan-name:{}", self.folder_name),
            ),
        ];
        resources.extend(
            self.confirmed_events
                .iter()
                .copied()
                .map(|event| write_reservations::calendar_event(&self.athlete_id, event)),
        );
        if let Some(plan) = self.confirmed_plan {
            resources.push(write_reservations::plan(&self.owner_id, plan));
            resources.push(
                runningcoach_data::preferences_access::PreferenceResources::plan(&plan.to_string()),
            );
        }
        if let Some(folder_id) = self.progress.folder_id {
            resources.push(write_reservations::plan(&self.owner_id, folder_id));
            resources.push(
                runningcoach_data::preferences_access::PreferenceResources::plan(
                    &folder_id.to_string(),
                ),
            );
        }
        ResourceSet::new(resources)
    }

    pub fn static_details(&self) -> serde_json::Value {
        let mut value = serde_json::to_value(self).expect("pending plan details serialize");
        value
            .as_object_mut()
            .expect("pending plan details are an object")
            .insert(
                "progress".to_string(),
                serde_json::to_value(&self.progress).expect("pending progress serializes"),
            );
        value
    }
}

pub type PendingPlanWrite = PendingPlanWriteV1;

pub fn pending_intent(pending: &PendingPlanWrite) -> Result<PendingIntent, PlanRecoveryError> {
    validate_pending(pending)?;
    Ok(PendingIntent {
        schema_version: runningcoach_data::pending_intent::CURRENT_INTENT_SCHEMA,
        id: pending.id.clone(),
        operation: PLAN_WRITE_OPERATION.to_string(),
        details: pending.static_details(),
        resources: pending.resources(),
    })
}

pub fn decode_pending(intent: &PendingIntent) -> Result<PendingPlanWrite, PlanRecoveryError> {
    if intent.operation != PLAN_WRITE_OPERATION {
        return Err(PlanRecoveryError::new(
            "This pending operation is not a plan write.",
        ));
    }
    let pending: PendingPlanWrite = serde_json::from_value(intent.details.clone())
        .map_err(|_| PlanRecoveryError::new("The pending plan intent is invalid."))?;
    validate_pending(&pending)?;
    let canonical = pending_intent(&pending)?;
    if canonical.id != intent.id
        || canonical.operation != intent.operation
        || canonical.schema_version != intent.schema_version
        || canonical.resources != intent.resources
    {
        return Err(PlanRecoveryError::new(
            "The pending plan intent identity or reservations changed.",
        ));
    }
    Ok(pending)
}

pub fn validate_pending(pending: &PendingPlanWrite) -> Result<(), PlanRecoveryError> {
    if pending.schema_version != PLAN_WRITE_DETAIL_SCHEMA
        || pending.id.trim().is_empty()
        || pending.owner_id.trim().is_empty()
        || pending.athlete_id.trim().is_empty()
        || pending.folder_name.trim().is_empty()
        || !matches!(pending.method.as_str(), "DANIELS" | "SINGLES")
    {
        return Err(PlanRecoveryError::new(
            "The pending plan identity is invalid.",
        ));
    }
    if pending.progress.workout_ids.len() > pending.workouts.len()
        || pending.progress.removed.iter().any(|id| {
            !pending
                .progress
                .to_remove
                .as_ref()
                .is_some_and(|list| list.contains(id))
        })
        || pending
            .confirmed_event_dates
            .keys()
            .any(|id| !pending.confirmed_events.contains(id))
        || pending
            .progress
            .folder_id
            .is_some_and(|folder_id| folder_id <= 0)
    {
        return Err(PlanRecoveryError::new(
            "The pending plan progress is invalid.",
        ));
    }
    pending.record.validate_schema().map_err(|error| {
        PlanRecoveryError::new(format!("The pending plan record is invalid: {error}"))
    })?;
    Ok(())
}

pub fn fingerprint(pending: &PendingPlanWrite) -> String {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut value = DefaultHasher::new();
    serde_json::to_string(pending)
        .expect("progress serializes")
        .hash(&mut value);
    format!("{:016x}", value.finish())
}

pub fn recovery_step_name(step: PlanWriteStep) -> &'static str {
    match step {
        PlanWriteStep::Folder => "folder",
        PlanWriteStep::FolderDetails => "folderDetails",
        PlanWriteStep::Workout => "workout",
        PlanWriteStep::Apply => "apply",
        PlanWriteStep::Record => "record",
        PlanWriteStep::Remove => "remove",
        PlanWriteStep::Verify => "verify",
    }
}

pub trait PlanWriteRecovery: MaybeSend + MaybeSync {
    fn pending(&self) -> BoxFuture<'_, Result<Vec<PendingPlanWrite>, PlanRecoveryError>>;

    fn begin<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>>;

    fn update<'a>(
        &'a self,
        previous: &'a PendingPlanWrite,
        next: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<Option<PendingPlanWrite>, PlanRecoveryError>>;

    fn finish<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
    ) -> BoxFuture<'a, Result<bool, PlanRecoveryError>>;

    fn with_pending<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        work: BoxFuture<'a, CreateResult>,
    ) -> BoxFuture<'a, Result<CreateResult, PlanRecoveryError>>;

    fn load_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>>;

    fn update_preferences<'a>(
        &'a self,
        pending: &'a PendingPlanWrite,
        resources: &'a ResourceSet,
        transform: runningcoach_data::preferences_access::SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PlanRecoveryError>>;
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlanRecoveryError {
    pub message: String,
}

impl PlanRecoveryError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
        }
    }
}

impl std::fmt::Display for PlanRecoveryError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for PlanRecoveryError {}

pub type SharedPlanWriteRecovery = Arc<dyn PlanWriteRecovery>;

pub fn exact_resources_changed(previous: &PendingPlanWrite, next: &PendingPlanWrite) -> bool {
    previous.resources() != next.resources()
}

pub fn all_confirmed_events(pending: &PendingPlanWrite) -> BTreeSet<i64> {
    pending.confirmed_events.iter().copied().collect()
}

pub fn plan_resource_variants(owner: &str, folder: i64) -> [Resource; 2] {
    [
        write_reservations::plan(owner, folder),
        runningcoach_data::preferences_access::PreferenceResources::plan(&folder.to_string()),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_data::preference_records::PlanRecord;

    fn pending() -> PendingPlanWrite {
        PendingPlanWrite {
            schema_version: PLAN_WRITE_DETAIL_SCHEMA,
            id: "plan-synthetic".to_string(),
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            selection_epoch: 7,
            draft_revision: 11,
            folder_name: "Synthetic plan".to_string(),
            folder_start: NaiveDate::from_ymd_opt(2026, 12, 7).unwrap(),
            start_date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
            apply: true,
            method: "DANIELS".to_string(),
            race_date: None,
            confirmed_plan: Some(12),
            confirmed_events: vec![101, 102],
            confirmed_event_dates: BTreeMap::from([
                (101, NaiveDate::from_ymd_opt(2026, 12, 10).unwrap()),
                (102, NaiveDate::from_ymd_opt(2026, 12, 11).unwrap()),
            ]),
            replacement_start_date: Some(NaiveDate::from_ymd_opt(2026, 12, 9).unwrap()),
            workouts: vec![PendingPlanWorkout {
                day: 2,
                date: NaiveDate::from_ymd_opt(2026, 12, 9).unwrap(),
                name: "Easy".to_string(),
                description: "5 km easy".to_string(),
            }],
            record: PlanRecord {
                folder_id: 1,
                owner_id: "owner".to_string(),
                athlete_id: "runner".to_string(),
                method: "DANIELS".to_string(),
                plan_type: "BASE".to_string(),
                origin: runningcoach_data::preference_records::plan_origin::GENERATED.to_string(),
                ..Default::default()
            },
            starting_ctl: Some(40),
            starting_atl: Some(12),
            progress: PendingPlanProgress::default(),
        }
    }

    #[test]
    fn pending_plan_advances_through_the_exact_write_steps() {
        let mut value = pending();
        assert_eq!(PlanWriteStep::Folder, value.step());
        value.progress.folder_id = Some(99);
        assert_eq!(PlanWriteStep::FolderDetails, value.step());
        value.progress.folder_details_written = true;
        assert_eq!(PlanWriteStep::Workout, value.step());
        value.progress.workout_ids.push(501);
        assert_eq!(PlanWriteStep::Apply, value.step());
        value.progress.applied = true;
        assert_eq!(PlanWriteStep::Record, value.step());
        value.progress.to_remove = Some(vec![101]);
        assert_eq!(PlanWriteStep::Remove, value.step());
        value.progress.removed.push(101);
        assert_eq!(PlanWriteStep::Verify, value.step());
    }

    #[test]
    fn pending_intent_round_trips_only_the_exact_canonical_value() {
        let pending = pending();
        let intent = pending_intent(&pending).unwrap();
        assert_eq!(pending, decode_pending(&intent).unwrap());

        let mut changed = intent.clone();
        changed.resources = ResourceSet::new(changed.resources.iter().take(1).cloned());
        assert!(decode_pending(&changed).is_err());
        let mut malformed = intent;
        malformed.details["progress"]["folderId"] = serde_json::json!(-1);
        assert!(decode_pending(&malformed).is_err());
    }

    #[test]
    fn adopting_a_folder_expands_only_the_plan_resources() {
        let initial = pending();
        let mut adopted = initial.clone();
        adopted.progress.folder_id = Some(99);
        assert!(exact_resources_changed(&initial, &adopted));
        assert!(adopted
            .resources()
            .contains(&write_reservations::plan("owner", 99)));
        assert!(!initial
            .resources()
            .contains(&write_reservations::plan("owner", 99)));
        assert_ne!(fingerprint(&initial), fingerprint(&adopted));
    }

    #[test]
    fn all_confirmed_events_are_exact_and_deduplicated() {
        let mut value = pending();
        value.confirmed_events.push(101);
        assert_eq!(BTreeSet::from([101, 102]), all_confirmed_events(&value));
    }
}
