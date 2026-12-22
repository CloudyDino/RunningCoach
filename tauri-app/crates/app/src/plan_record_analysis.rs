//! What a plan record says about its plan: its method, unit, walk counting, weekly runs, ceiling
//! and realignment eligibility, and the classification it asks for.
//!
//! Mirrors Kotlin's `PlanRecordAnalysis.kt`. Kotlin's `internal`/public extensions and properties
//! become `pub` free functions here, as the batch-39 helpers are; a Kotlin `val X.y` on a nullable
//! receiver (`PlanRecord?.planUnit`) becomes a function taking `Option<&PlanRecord>`. Where a
//! Kotlin mapping `throw`s (`DayOfWeek.valueOf`, `LocalDate.parse`), the Rust mirror returns
//! `Result<_, MappingError>`, as the batch-38 mappings do. Kotlin default arguments (`method`,
//! `asBuilt`) become explicit parameters.

use std::collections::BTreeSet;

use chrono::NaiveDate;
use indexmap::IndexSet;
use runningcoach_data::preference_records::{AthleteSettings, PlanRecord};
use runningcoach_domain::analysed_plan::AnalysedPlan;
use runningcoach_domain::analytics;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_generator::DayNum;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::realign_input::RealignInput;
use runningcoach_domain::realigner::Realigner;
use runningcoach_domain::revisable::Revisable;
use runningcoach_domain::training_method::{method_for, MethodId, TrainingMethod};
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::{DistanceUnit, VolumeUnit};

use crate::dto_mapping;
use crate::names;
use crate::MappingError;

/// `AthleteSettings.ceiling(unit)`: the athlete's own volume ceiling in `unit`, metres or seconds;
/// None for the default.
pub fn settings_ceiling(settings: &AthleteSettings, unit: VolumeUnit) -> Option<f64> {
    match unit {
        VolumeUnit::DistanceM => settings.volume_ceiling_meters,
        VolumeUnit::TimeSec => settings.volume_ceiling_seconds,
    }
}

/// `AthleteSettings.withCeiling(unit, value)`: these settings with the volume ceiling in `unit`
/// set to `value`; None removes it, so the default applies.
pub fn with_ceiling(
    settings: &AthleteSettings,
    unit: VolumeUnit,
    value: Option<f64>,
) -> AthleteSettings {
    match unit {
        VolumeUnit::DistanceM => AthleteSettings {
            volume_ceiling_meters: value,
            ..settings.clone()
        },
        VolumeUnit::TimeSec => AthleteSettings {
            volume_ceiling_seconds: value,
            ..settings.clone()
        },
    }
}

/// `PlanRecord.ceiling(unit)`: a plan-specific ceiling override in the plan method's unit.
pub fn record_ceiling(record: &PlanRecord, unit: VolumeUnit) -> Option<f64> {
    match unit {
        VolumeUnit::DistanceM => record.volume_ceiling_meters,
        VolumeUnit::TimeSec => record.volume_ceiling_seconds,
    }
}

/// `PlanRecord.hasCeilingSetting(unit)`: whether the ceiling is an explicit plan setting,
/// including an explicit clear.
pub fn has_ceiling_setting(record: &PlanRecord, unit: VolumeUnit) -> bool {
    match unit {
        VolumeUnit::DistanceM => record.volume_ceiling_meters_configured,
        VolumeUnit::TimeSec => record.volume_ceiling_seconds_configured,
    }
}

/// `PlanRecord.methodId`: the method this record names, None for a name the app does not know.
pub fn method_id(record: &PlanRecord) -> Option<MethodId> {
    names::method_id_from_name(&record.method)
}

/// `PlanRecord.realignInput` (the property): what this record says its plan was built from, for
/// realigning it (SPEC AC 133); None for a plan that is not realigned: one not built here, a
/// Post-race plan, a Race plan without its race, or one recorded before its run days were, which
/// therefore offers no Realign action anywhere. A stored weekday this build does not know throws
/// in the Kotlin, so this is a `Result`.
pub fn realign_input(record: &PlanRecord) -> Result<Option<RealignInput>, MappingError> {
    if record.external() || record.plan_type == names::plan_type_name(PlanType::PostRace) {
        return Ok(None);
    }
    let days = match record.run_days.as_ref() {
        Some(days) => days,
        None => return Ok(None),
    };
    let long_run = match record.long_run_day.as_deref() {
        Some(long_run) => long_run,
        None => return Ok(None),
    };
    let race = record
        .race_distance_meters
        .filter(|_| record.goal_race_date().is_some());
    if record.plan_type == names::plan_type_name(PlanType::Race) && race.is_none() {
        return Ok(None);
    }
    let run_days: BTreeSet<DayNum> = days
        .iter()
        .map(|day| names::weekday_from_name(day))
        .collect::<Result<BTreeSet<_>, _>>()?;
    let long_run_day = names::weekday_from_name(long_run)?;
    Ok(Some(RealignInput {
        race_distance_m: race,
        run_days,
        long_run_day,
        peak_ceiling: record.peak_ceiling,
        down_week_every: record.down_week_every,
        build_peak_week: record.build_peak_week,
    }))
}

/// `realignInput(generated, applied, athleteId, ownerId)` (the function): what the Realign card
/// realigns the plan `generated` records from, for `athlete_id` under `owner_id` (SPEC AC 133,
/// 226, 227): its [`realign_input`], when [`Realigner::realignable`] says the plan, `applied` or
/// not, is realigned for them; else None. The analysis, and so the automatic card and an Away
/// card's Realign action, and the Plan screen's action all ask it.
pub fn realign_input_for(
    generated: Option<&PlanRecord>,
    applied: bool,
    athlete_id: &str,
    owner_id: &str,
) -> Result<Option<RealignInput>, MappingError> {
    let Some(record) = generated else {
        return Ok(None);
    };
    let Some(input) = realign_input(record)? else {
        return Ok(None);
    };
    let intent = dto_mapping::plan_intent(record)?;
    if Realigner::realignable(
        intent.plan_type,
        revisable(generated, applied, athlete_id, owner_id),
    ) {
        Ok(Some(input))
    } else {
        Ok(None)
    }
}

/// `PlanRecord.builtFor(athleteId, ownerId)`: whether this record names `athlete_id` and
/// `owner_id`, those its plan was built here for (SPEC AC 61).
pub fn built_for(record: &PlanRecord, athlete_id: &str, owner_id: &str) -> bool {
    record.athlete_id == athlete_id && record.owner_id == owner_id
}

/// `revisable(generated, applied, athleteId, ownerId)`: whether the plan `generated` records,
/// built here, may be revised or realigned for `athlete_id` under `owner_id`: only the
/// athlete's `applied` plan, built for them (SPEC AC 61).
pub fn revisable(
    generated: Option<&PlanRecord>,
    applied: bool,
    athlete_id: &str,
    owner_id: &str,
) -> Revisable {
    match generated {
        None => Revisable::NotBuiltHere,
        Some(_) if !applied => Revisable::NotApplied,
        Some(record) if !built_for(record, athlete_id, owner_id) => Revisable::OtherAthlete,
        Some(_) => Revisable::Yes,
    }
}

/// `PlanRecord?.trainingMethod`: the method a plan with this record is read under: the one it
/// names, else Daniels, also with no record.
pub fn training_method(record: Option<&PlanRecord>) -> TrainingMethod {
    record
        .and_then(method_id)
        .map(method_for)
        .unwrap_or_else(|| method_for(MethodId::Daniels))
}

/// `PlanRecord?.planUnit`: the unit a plan with this record is written in (QA-6): the one it
/// names, else miles, the unit of every plan written before units were stored, of an external
/// plan and with no record.
pub fn plan_unit(record: Option<&PlanRecord>) -> DistanceUnit {
    record
        .and_then(|record| record.distance_unit.as_deref())
        .and_then(names::distance_unit_from_name)
        .unwrap_or(DistanceUnit::MI)
}

/// `PlanRecord?.walksCountedIn`: whether a plan with this record measures its volume with walks
/// counted (COR-1): unless the record says its plan was sized in running distance, as every plan
/// generated since QA-24 is. A plan written before, an external plan and one with no record count
/// them, as they were sized or are read.
pub fn walks_counted_in(record: Option<&PlanRecord>) -> bool {
    record
        .and_then(|record| record.walks_counted)
        .unwrap_or(true)
}

/// `runsPerWeek(record, plan)`: the weekly runs `plan`'s rules judge it at: `record`'s, else its
/// busiest week's count. An empty folder has no runs to share a week's volume between; one keeps
/// the per-run division defined.
pub fn runs_per_week(record: Option<&PlanRecord>, plan: Option<&AnalysedPlan>) -> i32 {
    let from_record = record.and_then(|record| record.runs_per_week);
    let from_plan = plan.and_then(|plan| {
        (0..plan.week_count())
            .map(|week| plan.week(week).len() as i32)
            .max()
    });
    from_record.or(from_plan).unwrap_or(1).max(1)
}

/// `planCeiling(settings, unit, plan, applied, record, asBuilt)`: the ceiling rule 1 holds `plan`
/// to, in `unit`. As the analysis reads it (SPEC AC 147): `settings`' override, else for the
/// `applied` plan the peak its `record` stores, else that plan's highest week; a plan that is not
/// applied sets none. A plan's own checks (`as_built`: the plan builder's, and a move's rule
/// table, move SPEC AC 56) hold a generated plan to the ceiling it was built under, its record's
/// stored peak, applied or not and whatever the override; an external plan, or a generated one
/// whose record predates stored peaks, is held to the analysis's (move SPEC AC 64).
pub fn plan_ceiling(
    settings: &AthleteSettings,
    unit: VolumeUnit,
    plan: Option<&AnalysedPlan>,
    applied: bool,
    record: Option<&PlanRecord>,
    as_built: bool,
) -> Option<f64> {
    if let Some(record) = record {
        if as_built && !record.external() {
            if let Some(peak) = record.peak_ceiling {
                return Some(peak);
            }
        }
    }
    let generated_applied = record.filter(|record| applied && !record.external());
    let shared = generated_applied.filter(|record| has_ceiling_setting(record, unit));
    match shared.and_then(|record| record_ceiling(record, unit)) {
        Some(ceiling) => Some(ceiling),
        None => analytics::effective_ceiling(
            settings_ceiling(settings, unit).filter(|_| generated_applied.is_none()),
            plan.filter(|_| applied),
            record.and_then(|record| record.peak_ceiling),
        ),
    }
}

/// `classifyPlan(folder, workouts, record, method)`: classifies a folder without restoring
/// workouts recorded as deleted, even if they remain in the remote folder.
pub fn classify_plan(
    folder: &FolderSnapshot,
    workouts: &[PlanWorkout],
    record: Option<&PlanRecord>,
    method: &TrainingMethod,
) -> Result<AnalysedPlan, MappingError> {
    let deleted: IndexSet<i64> = record
        .map(|record| record.recorded_deletions())
        .unwrap_or_default();
    let kept: Vec<PlanWorkout> = workouts
        .iter()
        .filter(|workout| !deleted.contains(&workout.id))
        .cloned()
        .collect();
    let paces = workout_classifier::labelled_paces(&kept);
    let race_date = record
        .and_then(|record| record.goal_race_date())
        .map(|date| {
            NaiveDate::parse_from_str(date, "%Y-%m-%d")
                .map_err(|_| MappingError::InvalidDate(date.to_string()))
        })
        .transpose()?;
    let requested_start_date = record
        .and_then(|record| record.requested_start_date.as_deref())
        .map(|date| {
            NaiveDate::parse_from_str(date, "%Y-%m-%d")
                .map_err(|_| MappingError::InvalidDate(date.to_string()))
        })
        .transpose()?;
    Ok(workout_classifier::classify(
        folder,
        &kept,
        method,
        race_date,
        &paces,
        requested_start_date,
        record.is_none_or(|record| record.external()),
        plan_unit(record),
        walks_counted_in(record),
    ))
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use chrono::NaiveDate;
    use runningcoach_data::preference_records::{
        deletion_state, plan_origin, AthleteSettings, DeletedWorkoutRecord, PlanRecord,
    };
    use runningcoach_domain::analysed_plan::AnalysedPlan;
    use runningcoach_domain::folder_snapshot::FolderSnapshot;
    use runningcoach_domain::plan_workout::PlanWorkout;
    use runningcoach_domain::revisable::Revisable;
    use runningcoach_domain::training_method::{DanielsMethod, TrainingMethod};
    use runningcoach_domain::workout_model::{DistanceUnit, VolumeUnit};

    use super::*;

    // Mirrors PlanRecordAnalysisTest's `private val plan`.
    fn plan_record() -> PlanRecord {
        PlanRecord {
            folder_id: 1,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "unknown".to_string(),
            ..Default::default()
        }
    }

    // Mirrors PlanRecordAnalysisTest's `FolderSnapshot(1, "plan", LocalDate(2026, 12, 7))`.
    fn folder_snapshot() -> FolderSnapshot {
        FolderSnapshot {
            id: 1,
            name: "plan".to_string(),
            start_date: Some(NaiveDate::from_ymd_opt(2026, 12, 7).expect("a valid date")),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    // Mirrors PlanRecordAnalysisTest's `AnalysedPlan(FolderSnapshot(...), DanielsMethod(), emptyMap(), emptyList())`.
    fn analysed_plan() -> AnalysedPlan {
        AnalysedPlan {
            folder: folder_snapshot(),
            method: TrainingMethod::Daniels(DanielsMethod::default()),
            paces: HashMap::new(),
            workouts: Vec::new(),
            bands: None,
            requested_start_date: None,
            external: false,
            distance_unit: DistanceUnit::MI,
            walks_counted: false,
            labels_first: false,
        }
    }

    // Mirrors PlanRecordAnalysisTest.`revision requires a matching owner and athlete and an applied plan`.
    #[test]
    fn revision_requires_a_matching_owner_and_athlete_and_an_applied_plan() {
        let plan = plan_record();
        assert_eq!(
            revisable(None, true, "athlete", "owner"),
            Revisable::NotBuiltHere
        );
        assert_eq!(
            revisable(Some(&plan), false, "athlete", "owner"),
            Revisable::NotApplied
        );
        assert_eq!(
            revisable(Some(&plan), true, "other", "owner"),
            Revisable::OtherAthlete
        );
        assert_eq!(
            revisable(Some(&plan), true, "athlete", "other"),
            Revisable::OtherAthlete
        );
        assert_eq!(
            revisable(Some(&plan), true, "athlete", "owner"),
            Revisable::Yes
        );
    }

    // Mirrors PlanRecordAnalysisTest.`legacy records preserve units and realignment eligibility`.
    // Kotlin's `assertNull(plan.realignInput)` becomes an equality with None; the Kotlin
    // `plan.copy(...)` becomes a struct update over a clone.
    #[test]
    fn legacy_records_preserve_units_and_realignment_eligibility() {
        let plan = plan_record();
        assert_eq!(plan_unit(Some(&plan)), DistanceUnit::MI);
        assert!(walks_counted_in(Some(&plan)));
        assert_eq!(realign_input(&plan).expect("the record reads"), None);
        let external = PlanRecord {
            origin: plan_origin::EXTERNAL.to_string(),
            ..plan.clone()
        };
        assert_eq!(realign_input(&external).expect("the record reads"), None);
        let with_days = PlanRecord {
            run_days: Some(vec!["MONDAY".to_string()]),
            long_run_day: Some("MONDAY".to_string()),
            ..plan.clone()
        };
        assert_eq!(realign_input(&with_days).expect("the record reads"), None);
        let with_runs_zero = PlanRecord {
            runs_per_week: Some(0),
            ..plan.clone()
        };
        assert_eq!(runs_per_week(Some(&with_runs_zero), None), 1);
    }

    // Mirrors PlanRecordAnalysisTest.`built ceiling takes precedence only for generated plans`.
    #[test]
    fn built_ceiling_takes_precedence_only_for_generated_plans() {
        let settings = AthleteSettings {
            volume_ceiling_meters: Some(20000.0),
            ..Default::default()
        };
        let plan = plan_record();
        let with_peak = PlanRecord {
            peak_ceiling: Some(30000.0),
            ..plan.clone()
        };
        assert_eq!(
            plan_ceiling(
                &settings,
                VolumeUnit::DistanceM,
                None,
                false,
                Some(&with_peak),
                true
            ),
            Some(30000.0)
        );
        let external = PlanRecord {
            peak_ceiling: Some(30000.0),
            origin: plan_origin::EXTERNAL.to_string(),
            ..plan.clone()
        };
        assert_eq!(
            plan_ceiling(
                &settings,
                VolumeUnit::DistanceM,
                None,
                false,
                Some(&external),
                true
            ),
            Some(20000.0)
        );
    }

    // Mirrors PlanRecordAnalysisTest.`shared plan ceiling overrides legacy local ceiling and an
    // explicit clear uses the built peak`.
    #[test]
    fn shared_plan_ceiling_overrides_legacy_local_ceiling_and_an_explicit_clear_uses_the_built_peak(
    ) {
        let settings = AthleteSettings {
            volume_ceiling_meters: Some(20000.0),
            ..Default::default()
        };
        let shared = PlanRecord {
            peak_ceiling: Some(30000.0),
            volume_ceiling_meters: Some(15000.0),
            volume_ceiling_meters_configured: true,
            ..plan_record()
        };
        let applied_plan = analysed_plan();
        assert_eq!(
            plan_ceiling(
                &settings,
                VolumeUnit::DistanceM,
                Some(&applied_plan),
                true,
                Some(&shared),
                false
            ),
            Some(15000.0)
        );
        let cleared = PlanRecord {
            volume_ceiling_meters: None,
            ..shared.clone()
        };
        assert_eq!(
            plan_ceiling(
                &settings,
                VolumeUnit::DistanceM,
                Some(&applied_plan),
                true,
                Some(&cleared),
                false
            ),
            Some(30000.0)
        );
        let with_peak = PlanRecord {
            peak_ceiling: Some(30000.0),
            ..plan_record()
        };
        assert_eq!(
            plan_ceiling(
                &settings,
                VolumeUnit::DistanceM,
                Some(&applied_plan),
                true,
                Some(&with_peak),
                false
            ),
            Some(30000.0),
            "an older generated plan uses its stored peak, not the device-only fallback"
        );
    }

    // Mirrors PlanRecordAnalysisTest.`recorded deletions are never restored from an unchanged
    // remote folder`. Kotlin's `classifyPlan(folder, workouts, record)` defaults `method` to
    // `record.trainingMethod`; the Rust mirror states it explicitly.
    #[test]
    fn recorded_deletions_are_never_restored_from_an_unchanged_remote_folder() {
        let folder = folder_snapshot();
        let workouts = vec![
            PlanWorkout {
                id: 10,
                folder_id: 1,
                day: 0,
                name: "Easy".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 11,
                folder_id: 1,
                day: 1,
                name: "Easy".to_string(),
                description: None,
                doc: None,
            },
        ];
        let deletion = DeletedWorkoutRecord {
            date: "2026-12-07".to_string(),
            athlete_id: "athlete".to_string(),
            event_id: 100,
            state: deletion_state::EVENT_REMOVED.to_string(),
            accepted: Vec::new(),
        };
        let record = PlanRecord {
            deleted_workouts: indexmap::IndexMap::from([(10, deletion)]),
            ..plan_record()
        };
        let result = classify_plan(
            &folder,
            &workouts,
            Some(&record),
            &training_method(Some(&record)),
        )
        .expect("the folder classifies");
        assert_eq!(
            result
                .workouts
                .iter()
                .map(|workout| workout.workout.id)
                .collect::<Vec<_>>(),
            vec![11]
        );
    }
}
