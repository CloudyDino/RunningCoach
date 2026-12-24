//! The 03-owned read and rewrite contract for local plan records and current folder details.
//! It never creates durable safety state and never treats an old Kotlin marker as ownership.

use std::collections::{BTreeSet, HashMap};
use std::sync::Arc;

use runningcoach_data::commissioning::{
    CommissioningError, CommissioningProbe, CommissioningRegistry, ProbeResult,
};
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_data::plan_details_block::{
    replace, PlanDetailsRead, SharedPlanDetails, PLAN_DETAILS_SCHEMA_VERSION,
};
use runningcoach_data::preference_records::{
    plan_origin, FitnessAnchorRecord, PlanRecord, SharedPlanDetailsBaseline,
};
use runningcoach_domain::anchor::{self, AnchorCandidate};
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_request_validator;
use runningcoach_domain::plan_revision;

use crate::app_session::AppSession;
use crate::calendar_session::{
    CalendarPlanContext, CalendarPlanReadScope, CalendarPlanReadStatus, CalendarPlanReads,
};
use crate::names::{
    anchor_source_from_name, distance_unit_from_name, method_id_from_name, plan_type_from_name,
    weekday_from_name,
};

pub const PLAN_DETAILS_COMMISSIONING_OPERATION: &str = "plan-details";

#[derive(Clone, Debug, PartialEq)]
pub struct SharedPlanReadScope {
    pub owner_id: String,
    pub athlete_id: String,
    pub folder: FolderSnapshot,
    pub applied_folder_id: Option<i64>,
    pub local_record: Option<PlanRecord>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct SharedPlanFound {
    pub record: PlanRecord,
    pub shared: Option<SharedPlanDetails>,
    pub local_history_available: bool,
    pub applied: bool,
}

#[derive(Clone, Debug, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum SharedPlanRead {
    Found(SharedPlanFound),
    ProvenAbsent,
    Foreign,
    Malformed(String),
    Unreadable(String),
}

impl SharedPlanRead {
    pub fn unreadable(message: impl Into<String>) -> Self {
        Self::Unreadable(message.into())
    }
}

pub fn read(scope: SharedPlanReadScope) -> SharedPlanRead {
    if !source_matches(&scope) {
        return SharedPlanRead::Foreign;
    }
    let Some(local) = matching_local(&scope) else {
        return match scope.local_record {
            Some(_) => SharedPlanRead::Foreign,
            None => read_without_local(&scope),
        };
    };
    if let Err(message) = validate_record(&local, &scope) {
        return SharedPlanRead::Malformed(message);
    }
    read_with_local(&scope, local)
}

fn read_without_local(scope: &SharedPlanReadScope) -> SharedPlanRead {
    match PlanDetailsRead::from_description(scope.folder.description.as_deref()) {
        PlanDetailsRead::Found(shared) => found_from_shared(scope, shared, None),
        PlanDetailsRead::Absent => SharedPlanRead::ProvenAbsent,
        PlanDetailsRead::Foreign => SharedPlanRead::Foreign,
        PlanDetailsRead::Malformed(message) => SharedPlanRead::Malformed(message),
        PlanDetailsRead::Unsupported { found, supported } => SharedPlanRead::Malformed(format!(
            "plan details use schema version {found}; this build supports {supported}"
        )),
    }
}

fn read_with_local(scope: &SharedPlanReadScope, local: PlanRecord) -> SharedPlanRead {
    match PlanDetailsRead::from_description(scope.folder.description.as_deref()) {
        PlanDetailsRead::Found(shared) => found_from_shared(scope, shared, Some(local)),
        PlanDetailsRead::Absent => SharedPlanRead::Found(SharedPlanFound {
            applied: scope.applied_folder_id == Some(scope.folder.id),
            record: local,
            shared: None,
            local_history_available: true,
        }),
        PlanDetailsRead::Foreign => SharedPlanRead::Foreign,
        PlanDetailsRead::Malformed(message) => SharedPlanRead::Malformed(message),
        PlanDetailsRead::Unsupported { found, supported } => SharedPlanRead::Malformed(format!(
            "plan details use schema version {found}; this build supports {supported}"
        )),
    }
}

fn found_from_shared(
    scope: &SharedPlanReadScope,
    shared: SharedPlanDetails,
    local: Option<PlanRecord>,
) -> SharedPlanRead {
    if shared.schema_version != PLAN_DETAILS_SCHEMA_VERSION {
        return SharedPlanRead::Malformed("the plan-details schema is unsupported".to_string());
    }
    let shared_record = shared.to_record();
    if let Err(message) = validate_record(&shared_record, scope) {
        return if identity_matches(&shared_record, scope) {
            SharedPlanRead::Malformed(message)
        } else {
            SharedPlanRead::Foreign
        };
    }
    let (record, local_history_available) = match local {
        Some(local) => (merge_shared(local, &shared), true),
        None => {
            let mut record = shared_record;
            record.shared_details_baseline = Some(SharedPlanDetailsBaseline::from(&record));
            (record, false)
        }
    };
    SharedPlanRead::Found(SharedPlanFound {
        record,
        shared: Some(shared),
        local_history_available,
        applied: scope.applied_folder_id == Some(scope.folder.id),
    })
}

pub fn rewrite_description(
    scope: &SharedPlanReadScope,
    record: &PlanRecord,
    existing_description: Option<&str>,
) -> Result<String, String> {
    validate_record(record, scope)?;
    match PlanDetailsRead::from_description(existing_description) {
        PlanDetailsRead::Found(existing) => {
            let existing_record = existing.to_record();
            validate_record(&existing_record, scope)?;
            if existing_record.folder_id != record.folder_id
                || existing_record.owner_id != record.owner_id
                || existing_record.athlete_id != record.athlete_id
            {
                return Err("the existing plan details belong to another plan".to_string());
            }
        }
        PlanDetailsRead::Absent => {}
        PlanDetailsRead::Foreign => return Err("the folder details are foreign".to_string()),
        PlanDetailsRead::Malformed(message) => return Err(message),
        PlanDetailsRead::Unsupported { found, supported } => {
            return Err(format!(
                "plan details use schema version {found}; this build supports {supported}"
            ))
        }
    }
    replace(
        existing_description,
        &SharedPlanDetails::from_record(record),
    )
    .map_err(|error| error.to_string())
}

fn matching_local(scope: &SharedPlanReadScope) -> Option<PlanRecord> {
    scope
        .local_record
        .clone()
        .filter(|record| identity_matches(record, scope))
}

fn source_matches(scope: &SharedPlanReadScope) -> bool {
    !scope.owner_id.trim().is_empty()
        && !scope.athlete_id.trim().is_empty()
        && scope.folder.id > 0
        && scope.folder.athlete_id.as_deref() == Some(scope.owner_id.as_str())
}

fn identity_matches(record: &PlanRecord, scope: &SharedPlanReadScope) -> bool {
    scope.folder.id == record.folder_id
        && scope.owner_id == record.owner_id
        && scope.athlete_id == record.athlete_id
}

fn validate_record(record: &PlanRecord, scope: &SharedPlanReadScope) -> Result<(), String> {
    record.validate_schema()?;
    if !source_matches(scope) || !identity_matches(record, scope) {
        return Err(
            "the plan does not belong to the current owner, athlete and folder".to_string(),
        );
    }
    if method_id_from_name(&record.method).is_none()
        || ![plan_origin::GENERATED, plan_origin::EXTERNAL].contains(&record.origin.as_str())
        || plan_type_from_name(&record.plan_type).is_err()
        || record
            .distance_unit
            .as_deref()
            .is_some_and(|unit| distance_unit_from_name(unit).is_none())
    {
        return Err("the plan method or intent is invalid".to_string());
    }
    if record.goal_time_sec.is_some_and(|goal| goal <= 0)
        || record
            .runs_per_week
            .is_some_and(|runs| !plan_request_validator::runs_per_week().contains(&runs))
        || record
            .taper_weeks
            .is_some_and(|weeks| !(0..=plan_request_validator::LONGEST_PLAN_WEEKS).contains(&weeks))
        || record
            .down_week_every
            .is_some_and(|every| !plan_request_validator::down_week_intervals().contains(&every))
        || !record.down_week_indexes.iter().all(|index| {
            (plan_revision::LAST_WEEK..=plan_request_validator::LONGEST_PLAN_WEEKS).contains(index)
        })
        || !unique(record.down_week_indexes.iter().copied())
        || !record
            .guard_held_weeks
            .iter()
            .all(|index| (0..=plan_request_validator::LONGEST_PLAN_WEEKS).contains(index))
        || !unique(record.guard_held_weeks.iter().copied())
        || !record
            .replaced_longest_runs
            .keys()
            .chain(record.replaced_volumes.keys())
            .all(|index| {
                (plan_revision::LAST_WEEK as i64
                    ..=plan_request_validator::LONGEST_PLAN_WEEKS as i64)
                    .contains(index)
            })
        || record
            .limited_weekdays
            .iter()
            .any(|(day, cap)| weekday_from_name(day).is_err() || cap.is_some_and(|cap| cap < 0))
        || record.stretches.iter().any(|stretch| {
            stretch.first > stretch.last
                || !matches!(stretch.availability.as_str(), "LIMITED" | "UNAVAILABLE")
                || stretch.cap_sec.is_some_and(|cap| cap < 0)
        })
        || record
            .run_caps
            .as_ref()
            .is_some_and(|caps| caps.values().any(|cap| !cap.is_finite() || *cap < 0.0))
        || record.run_days.as_ref().is_some_and(|days| {
            days.iter().any(|day| weekday_from_name(day).is_err()) || !unique(days.iter().cloned())
        })
        || record
            .long_run_day
            .as_deref()
            .is_some_and(|day| weekday_from_name(day).is_err())
        || record.revised_from.is_some_and(|folder| folder <= 0)
        || record
            .realigned_layoff
            .as_ref()
            .is_some_and(|range| range.first > range.last)
    {
        return Err("the shared plan intent is invalid".to_string());
    }
    if let Some(anchor) = &record.fitness_anchor {
        validate_anchor(anchor)?;
    }
    Ok(())
}

fn validate_anchor(anchor: &FitnessAnchorRecord) -> Result<(), String> {
    let Some(source) = anchor_source_from_name(&anchor.source) else {
        return Err("the fitness anchor source is invalid".to_string());
    };
    if anchor.activity_id.as_deref().is_some_and(str::is_empty) {
        return Err("the fitness anchor activity is invalid".to_string());
    }
    let candidate = AnchorCandidate {
        source,
        date: anchor.date,
        distance_m: anchor.distance_meters,
        time_sec: anchor.time_seconds,
        activity_id: anchor.activity_id.clone(),
    };
    if (anchor::anchor_vdot(&candidate) - anchor.vdot).abs() > 0.000_000_001 {
        return Err("the fitness anchor VDOT is invalid".to_string());
    }
    Ok(())
}

fn unique<T: Ord>(mut values: impl Iterator<Item = T>) -> bool {
    let mut seen = BTreeSet::new();
    values.all(|value| seen.insert(value))
}

fn merge_shared(local: PlanRecord, shared: &SharedPlanDetails) -> PlanRecord {
    let baseline = local.shared_details_baseline.clone();
    let shared_record = shared.to_record();
    let local_goal_differs = local.goal_time_sec != shared_record.goal_time_sec
        || local.goal_before_layoff != shared_record.goal_before_layoff;
    let goal_changed = baseline.as_ref().is_some_and(|baseline| {
        local.goal_time_sec != baseline.goal_time_sec
            || local.goal_before_layoff != baseline.goal_before_layoff
    });
    let goal_pending = local_goal_differs
        && (local
            .shared_details_pending
            .iter()
            .any(|field| field == "goal")
            || goal_changed);
    let local_meters_differ = local.volume_ceiling_meters != shared_record.volume_ceiling_meters
        || local.volume_ceiling_meters_configured != shared_record.volume_ceiling_meters_configured;
    let meters_changed = baseline.as_ref().is_some_and(|baseline| {
        local.volume_ceiling_meters != baseline.volume_ceiling_meters
            || local.volume_ceiling_meters_configured != baseline.volume_ceiling_meters_configured
    });
    let meters_pending = local_meters_differ
        && (local
            .shared_details_pending
            .iter()
            .any(|field| field == "volumeCeilingMeters")
            || meters_changed);
    let local_seconds_differ = local.volume_ceiling_seconds != shared_record.volume_ceiling_seconds
        || local.volume_ceiling_seconds_configured
            != shared_record.volume_ceiling_seconds_configured;
    let seconds_changed = baseline.as_ref().is_some_and(|baseline| {
        local.volume_ceiling_seconds != baseline.volume_ceiling_seconds
            || local.volume_ceiling_seconds_configured != baseline.volume_ceiling_seconds_configured
    });
    let seconds_pending = local_seconds_differ
        && (local
            .shared_details_pending
            .iter()
            .any(|field| field == "volumeCeilingSeconds")
            || seconds_changed);

    let mut merged = shared.apply_to(&local);
    if goal_pending {
        merged.goal_time_sec = local.goal_time_sec;
        merged.goal_before_layoff = local.goal_before_layoff.clone();
    }
    if meters_pending {
        merged.volume_ceiling_meters = local.volume_ceiling_meters;
        merged.volume_ceiling_meters_configured = local.volume_ceiling_meters_configured;
    }
    if seconds_pending {
        merged.volume_ceiling_seconds = local.volume_ceiling_seconds;
        merged.volume_ceiling_seconds_configured = local.volume_ceiling_seconds_configured;
    }

    let shared_baseline = SharedPlanDetailsBaseline::from(&shared_record);
    merged.shared_details_baseline = Some(SharedPlanDetailsBaseline {
        goal_time_sec: if goal_pending {
            baseline
                .as_ref()
                .and_then(|baseline| baseline.goal_time_sec)
        } else {
            shared_baseline.goal_time_sec
        },
        goal_before_layoff: if goal_pending {
            baseline
                .as_ref()
                .and_then(|baseline| baseline.goal_before_layoff.clone())
        } else {
            shared_baseline.goal_before_layoff
        },
        volume_ceiling_meters: if meters_pending {
            baseline
                .as_ref()
                .and_then(|baseline| baseline.volume_ceiling_meters)
        } else {
            shared_baseline.volume_ceiling_meters
        },
        volume_ceiling_meters_configured: if meters_pending {
            baseline
                .as_ref()
                .is_some_and(|baseline| baseline.volume_ceiling_meters_configured)
        } else {
            shared_baseline.volume_ceiling_meters_configured
        },
        volume_ceiling_seconds: if seconds_pending {
            baseline
                .as_ref()
                .and_then(|baseline| baseline.volume_ceiling_seconds)
        } else {
            shared_baseline.volume_ceiling_seconds
        },
        volume_ceiling_seconds_configured: if seconds_pending {
            baseline
                .as_ref()
                .is_some_and(|baseline| baseline.volume_ceiling_seconds_configured)
        } else {
            shared_baseline.volume_ceiling_seconds_configured
        },
    });
    merged.shared_details_pending.clear();
    if goal_pending {
        merged.shared_details_pending.insert("goal".to_string());
    }
    if meters_pending {
        merged
            .shared_details_pending
            .insert("volumeCeilingMeters".to_string());
    }
    if seconds_pending {
        merged
            .shared_details_pending
            .insert("volumeCeilingSeconds".to_string());
    }
    merged.shared_details_notice = (goal_pending
        && baseline.is_some()
        && (shared_record.goal_time_sec
            != baseline.as_ref().and_then(|value| value.goal_time_sec)
            || shared_record.goal_before_layoff
                != baseline
                    .as_ref()
                    .and_then(|value| value.goal_before_layoff.clone()))
        && local_goal_differs)
        || (meters_pending
            && baseline.is_some()
            && (shared_record.volume_ceiling_meters
                != baseline
                    .as_ref()
                    .and_then(|value| value.volume_ceiling_meters)
                || shared_record.volume_ceiling_meters_configured
                    != baseline
                        .as_ref()
                        .is_some_and(|value| value.volume_ceiling_meters_configured))
            && local_meters_differ)
        || (seconds_pending
            && baseline.is_some()
            && (shared_record.volume_ceiling_seconds
                != baseline
                    .as_ref()
                    .and_then(|value| value.volume_ceiling_seconds)
                || shared_record.volume_ceiling_seconds_configured
                    != baseline
                        .as_ref()
                        .is_some_and(|value| value.volume_ceiling_seconds_configured))
            && local_seconds_differ);
    merged
}

pub trait PlanDetailsProbeSource: MaybeSend + MaybeSync {
    fn owner_id(&self) -> &str;
    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CommissioningError>>;
}

impl PlanDetailsProbeSource for AppSession {
    fn owner_id(&self) -> &str {
        AppSession::owner_id(self)
    }

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CommissioningError>> {
        Box::pin(async move {
            self.reads
                .owner_folders()
                .await
                .map_err(|_| CommissioningError::new("could not read plan folders"))
        })
    }
}

pub struct PlanDetailsCommissioningProbe {
    source: Arc<dyn PlanDetailsProbeSource>,
}

impl PlanDetailsCommissioningProbe {
    pub fn new(source: Arc<dyn PlanDetailsProbeSource>) -> Self {
        Self { source }
    }

    pub fn for_session(session: Arc<AppSession>) -> Self {
        Self::new(session)
    }
}

impl CommissioningProbe for PlanDetailsCommissioningProbe {
    fn probe<'a>(
        &'a self,
        owner_id: &'a str,
    ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>> {
        Box::pin(async move {
            if owner_id.trim().is_empty() || self.source.owner_id() != owner_id {
                return Err(CommissioningError::new(
                    "the plan-details probe owner does not match",
                ));
            }
            let folders = self.source.owner_folders().await?;
            let artifact = folders.iter().any(|folder| {
                !matches!(
                    runningcoach_data::plan_details_block::decode(folder.description.as_deref()),
                    PlanDetailsRead::Absent | PlanDetailsRead::Foreign
                )
            });
            Ok(if artifact {
                ProbeResult::ArtifactFound
            } else {
                ProbeResult::NoArtifact
            })
        })
    }
}

pub fn register_plan_details(
    registry: &mut CommissioningRegistry,
    enabled: bool,
    probe: Box<dyn CommissioningProbe>,
) -> Result<(), CommissioningError> {
    registry.register_operation(PLAN_DETAILS_COMMISSIONING_OPERATION, enabled)?;
    registry.register_probe(PLAN_DETAILS_COMMISSIONING_OPERATION, probe)
}

#[derive(Debug, Default)]
pub struct SharedCalendarPlanReads;

impl CalendarPlanReads for SharedCalendarPlanReads {
    fn read(&self, scope: CalendarPlanReadScope) -> CalendarPlanContext {
        let mut reads: HashMap<i64, SharedPlanFound> = HashMap::new();
        let mut read_status = if scope.selected_folder_id.is_some() {
            CalendarPlanReadStatus::MissingContext
        } else {
            CalendarPlanReadStatus::NoPlan
        };
        for folder in &scope.folders {
            for athlete_id in &scope.connected_athlete_ids {
                let local_record = scope
                    .preferences
                    .plans
                    .get(&folder.id.to_string())
                    .cloned()
                    .filter(|record| record.athlete_id == *athlete_id);
                let result = read(SharedPlanReadScope {
                    owner_id: scope.owner_id.clone(),
                    athlete_id: athlete_id.clone(),
                    folder: folder.clone(),
                    applied_folder_id: scope.applied_folder_id,
                    local_record,
                });
                if scope.selected_folder_id == Some(folder.id) && athlete_id == &scope.athlete_id {
                    read_status = match &result {
                        SharedPlanRead::Found(_) => CalendarPlanReadStatus::Known,
                        SharedPlanRead::ProvenAbsent => CalendarPlanReadStatus::NeedsMethod,
                        SharedPlanRead::Unreadable(_) => CalendarPlanReadStatus::Unreadable,
                        SharedPlanRead::Foreign | SharedPlanRead::Malformed(_) => {
                            CalendarPlanReadStatus::MissingContext
                        }
                    };
                }
                if let SharedPlanRead::Found(found) = result {
                    reads.insert(folder.id, found);
                    break;
                }
            }
        }
        let methods = reads
            .iter()
            .map(|(folder_id, found)| (*folder_id, found.record.method.clone()))
            .collect();
        let selected = scope
            .selected_folder_id
            .and_then(|folder_id| reads.get(&folder_id))
            .filter(|found| found.record.athlete_id == scope.athlete_id);
        let applied = scope
            .applied_folder_id
            .and_then(|folder_id| reads.get(&folder_id))
            .filter(|found| found.record.athlete_id == scope.athlete_id);
        let event_ids = scope.event_ids.into_iter().collect::<Vec<_>>();
        let moved = selected
            .map(|found| {
                found
                    .record
                    .moved_events_of(&scope.athlete_id, &event_ids)
                    .into_iter()
                    .collect()
            })
            .unwrap_or_default();
        CalendarPlanContext {
            methods,
            method: selected.map(|found| found.record.method.clone()),
            walks_counted: selected
                .and_then(|found| found.record.walks_counted)
                .unwrap_or(true),
            moved,
            applied_moved: applied
                .map(|found| {
                    found
                        .record
                        .moved_events_of(&scope.athlete_id, &event_ids)
                        .keys()
                        .copied()
                        .collect()
                })
                .unwrap_or_default(),
            deleted_workouts: selected
                .map(|found| found.record.recorded_deletions().into_iter().collect())
                .unwrap_or_default(),
            prior_plan_names: scope
                .folders
                .into_iter()
                .map(|folder| (folder.id, folder.name))
                .collect(),
            prior_plan_cutoff: applied.and_then(|found| found.record.requested_start_date),
            settings_known: selected.is_some(),
            read_status,
        }
    }
}

trait DecodeShared {
    fn from_description(description: Option<&str>) -> PlanDetailsRead;
}

impl DecodeShared for PlanDetailsRead {
    fn from_description(description: Option<&str>) -> PlanDetailsRead {
        runningcoach_data::plan_details_block::decode(description)
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;
    use std::future::ready;

    use super::*;
    use crate::calendar_session::CalendarPlanReadScope;
    use runningcoach_data::plan_details_block::encode;
    use runningcoach_data::preference_records::{DeletedWorkoutRecord, MovedEventRecord};

    fn folder(description: Option<String>) -> FolderSnapshot {
        FolderSnapshot {
            id: 7,
            name: "March plan".to_string(),
            start_date: Some(date()),
            description,
            athlete_id: Some("owner".to_string()),
            starting_ctl: None,
            starting_atl: None,
        }
    }

    fn date() -> chrono::NaiveDate {
        chrono::NaiveDate::from_ymd_opt(2026, 12, 7).unwrap()
    }

    fn record() -> PlanRecord {
        PlanRecord {
            folder_id: 7,
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            method: "DANIELS".to_string(),
            requested_start_date: Some(date()),
            walks_counted: Some(false),
            ..PlanRecord::default()
        }
    }

    fn scope(folder: FolderSnapshot, local: Option<PlanRecord>) -> SharedPlanReadScope {
        SharedPlanReadScope {
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            folder,
            applied_folder_id: Some(7),
            local_record: local,
        }
    }

    fn with_block(record: &PlanRecord) -> String {
        encode(&SharedPlanDetails::from_record(record)).expect("block")
    }

    #[test]
    fn reads_local_and_shared_details_only_when_bound_to_the_current_folder() {
        let local = record();
        let description = format!("Coach note\n{}", with_block(&local));
        let found = read(scope(folder(Some(description)), Some(local.clone())));
        let SharedPlanRead::Found(found) = found else {
            panic!("the plan should be found");
        };
        assert_eq!(found.record.folder_id, 7);
        assert_eq!(found.record.walks_counted, Some(false));
        assert!(found.local_history_available);
        assert!(found.applied);
        assert!(found.shared.is_some());

        let wrong_local = PlanRecord {
            owner_id: "foreign".to_string(),
            ..local
        };
        assert_eq!(
            read(scope(
                folder(Some(with_block(&record()))),
                Some(wrong_local)
            )),
            SharedPlanRead::Foreign
        );
        assert_eq!(
            read(scope(
                FolderSnapshot {
                    athlete_id: Some("other-owner".to_string()),
                    ..folder(Some(with_block(&record())))
                },
                None,
            )),
            SharedPlanRead::Foreign
        );
    }

    #[test]
    fn distinguishes_absent_foreign_malformed_and_unreadable_reads() {
        assert_eq!(
            read(scope(folder(None), None)),
            SharedPlanRead::ProvenAbsent
        );
        assert_eq!(
            read(scope(
                folder(Some(
                    "<!-- runningcoach:v1\n{}\n/runningcoach -->".to_string()
                )),
                None,
            )),
            SharedPlanRead::Foreign
        );
        assert!(matches!(
            read(scope(
                folder(Some(
                    "<!-- runningcoach:plan-details\n{bad\n-->".to_string()
                )),
                Some(record()),
            )),
            SharedPlanRead::Malformed(_)
        ));
        assert!(matches!(
            SharedPlanRead::unreadable("the folder details could not be read"),
            SharedPlanRead::Unreadable(_)
        ));
    }

    #[test]
    fn read_side_merge_keeps_pending_local_goal_without_persisting_a_baseline() {
        let mut shared_record = record();
        shared_record.goal_time_sec = Some(3_000);
        shared_record.shared_details_baseline =
            Some(SharedPlanDetailsBaseline::from(&shared_record));
        let mut local = shared_record.clone();
        local.goal_time_sec = Some(3_300);
        local.shared_details_pending.insert("goal".to_string());
        let description = with_block(&shared_record);
        let SharedPlanRead::Found(found) =
            read(scope(folder(Some(description)), Some(local.clone())))
        else {
            panic!("the plan should be found");
        };
        assert_eq!(found.record.goal_time_sec, Some(3_300));
        assert!(found.record.shared_details_pending.contains("goal"));
        assert_eq!(
            found
                .record
                .shared_details_baseline
                .as_ref()
                .and_then(|baseline| baseline.goal_time_sec),
            Some(3_000)
        );
        assert_eq!(
            local
                .shared_details_baseline
                .as_ref()
                .and_then(|baseline| baseline.goal_time_sec),
            Some(3_000),
            "read-only merging must not mutate the local value"
        );

        let mut remote = record();
        remote.goal_time_sec = Some(3_600);
        let SharedPlanRead::Found(conflict) = read(scope(
            folder(Some(with_block(&remote))),
            Some(local.clone()),
        )) else {
            panic!("the plan should be found");
        };
        assert_eq!(conflict.record.goal_time_sec, Some(3_300));
        assert!(conflict.record.shared_details_notice);
    }

    #[test]
    fn rewrite_preserves_text_and_refuses_an_owned_scope_mismatch() {
        let record = record();
        let description = format!("Notes before\n{}", with_block(&record));
        let rewritten = rewrite_description(
            &scope(folder(Some(description.clone())), Some(record.clone())),
            &record,
            Some(&description),
        )
        .expect("rewrite");
        assert!(rewritten.starts_with("Notes before\n"));
        let mismatch = PlanRecord {
            athlete_id: "other".to_string(),
            ..record.clone()
        };
        assert!(rewrite_description(
            &scope(folder(Some(with_block(&record))), Some(record.clone())),
            &mismatch,
            Some(&description),
        )
        .is_err());
    }

    #[test]
    fn calendar_adapter_uses_only_validated_owned_records() {
        let mut local = record();
        local.moved_events.insert(
            99,
            MovedEventRecord {
                workout_id: 11,
                athlete_id: "runner".to_string(),
            },
        );
        local.deleted_workouts.insert(
            12,
            DeletedWorkoutRecord {
                date: date(),
                athlete_id: "runner".to_string(),
                event_id: 12,
                state: runningcoach_data::preference_records::deletion_state::COMPLETE.to_string(),
                accepted: Vec::new(),
            },
        );
        let folder = folder(Some(with_block(&local)));
        let preferences = runningcoach_data::preference_records::AppPreferences {
            plans: indexmap::IndexMap::from([("7".to_string(), local)]),
            ..Default::default()
        };
        let context = SharedCalendarPlanReads.read(CalendarPlanReadScope {
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            connected_athlete_ids: vec!["owner".to_string(), "runner".to_string()],
            folders: vec![folder],
            event_ids: HashSet::from([99]),
            selected_folder_id: Some(7),
            applied_folder_id: Some(7),
            preferences,
        });
        assert_eq!(context.method.as_deref(), Some("DANIELS"));
        assert!(context.settings_known);
        assert!(!context.walks_counted);
        assert_eq!(context.moved.get(&99), Some(&11));
        assert_eq!(context.applied_moved, HashSet::from([99]));
        assert_eq!(context.deleted_workouts, HashSet::from([12]));
        assert_eq!(context.prior_plan_cutoff, Some(date()));
    }

    struct FakeProbeSource {
        folders: Vec<FolderSnapshot>,
    }

    impl PlanDetailsProbeSource for FakeProbeSource {
        fn owner_id(&self) -> &str {
            "owner"
        }

        fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, CommissioningError>> {
            Box::pin(ready(Ok(self.folders.clone())))
        }
    }

    #[test]
    fn an_enabled_plan_operation_requires_its_registered_probe() {
        let probe = PlanDetailsCommissioningProbe::new(Arc::new(FakeProbeSource {
            folders: Vec::new(),
        }));
        let mut missing = CommissioningRegistry::new();
        missing
            .register_operation(PLAN_DETAILS_COMMISSIONING_OPERATION, true)
            .expect("operation");
        assert!(missing.require_enabled_probes().is_err());

        let mut registered = CommissioningRegistry::new();
        register_plan_details(&mut registered, true, Box::new(probe)).expect("probe");
        block_on(registered.probe_all("owner")).expect("no artifact");
    }

    #[test]
    fn the_probe_ignores_old_markers_but_finds_new_or_malformed_artifacts() {
        let old = FakeProbeSource {
            folders: vec![folder(Some(
                "<!-- runningcoach:v1\n{}\n/runningcoach -->".to_string(),
            ))],
        };
        let probe = PlanDetailsCommissioningProbe::new(Arc::new(old));
        assert_eq!(
            block_on(probe.probe("owner")).expect("probe"),
            ProbeResult::NoArtifact
        );

        for description in [
            with_block(&record()),
            "<!-- runningcoach:plan-details\n{bad\n-->".to_string(),
        ] {
            let probe = PlanDetailsCommissioningProbe::new(Arc::new(FakeProbeSource {
                folders: vec![folder(Some(description))],
            }));
            assert_eq!(
                block_on(probe.probe("owner")).expect("probe"),
                ProbeResult::ArtifactFound
            );
        }
    }

    fn block_on<F: std::future::Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let waker = std::task::Waker::noop();
        let mut context = std::task::Context::from_waker(waker);
        loop {
            match future.as_mut().poll(&mut context) {
                std::task::Poll::Ready(value) => return value,
                std::task::Poll::Pending => std::thread::yield_now(),
            }
        }
    }
}
