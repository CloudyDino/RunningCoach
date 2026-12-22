//! The record of a generated plan — GeneratedPlanRecordMapping.kt.

use runningcoach_data::preference_records::{plan_origin, FitnessAnchorRecord, PlanRecord};
use runningcoach_domain::plan_generator::{self, GeneratedPlan};
use runningcoach_domain::plan_goal::PlanGoal;
use runningcoach_domain::workout_model::DistanceUnit;

use crate::{names, plan_intent_mapping};

/// The record of [plan] written to folder [folder_id] for [athlete_id] under [owner_id] (SPEC AC
/// 131, 185): its spec's request values, basis, past-year peak and goal, and its intent. A Race plan
/// stores its goal race and a Post-race plan the race it recovers from, with its V_race; a Base or
/// Maintenance plan stores no race. [revised_from] names the folder a revised plan replaces.
pub(crate) fn plan_record(
    plan: &GeneratedPlan,
    folder_id: i64,
    owner_id: &str,
    athlete_id: &str,
    revised_from: Option<i64>,
) -> PlanRecord {
    let spec = &plan.spec;
    let (race_date, race_distance_m) = match &spec.goal {
        PlanGoal::Race { date, distance_m } => {
            (Some(date.format("%Y-%m-%d").to_string()), Some(*distance_m))
        }
        PlanGoal::PostRace { race } => (
            Some(race.race_date.format("%Y-%m-%d").to_string()),
            Some(race.race_distance_m),
        ),
        PlanGoal::Base { .. } | PlanGoal::Maintenance => (None, None),
    };
    let record = PlanRecord {
        folder_id,
        owner_id: owner_id.to_string(),
        athlete_id: athlete_id.to_string(),
        method: names::method_id_name(spec.method.id()).to_string(),
        race_date,
        race_distance_meters: race_distance_m,
        requested_start_date: Some(spec.start_date.format("%Y-%m-%d").to_string()),
        runs_per_week: Some(spec.runs_per_week),
        peak_ceiling: Some(spec.volume_ceiling),
        basis: plan_intent_mapping::progression_basis_record(&spec.basis),
        goal_time_sec: spec.goal_time_sec,
        origin: plan_origin::GENERATED.to_string(),
        down_week_every: spec.down_week_every,
        run_days: Some(
            plan_generator::schedule(spec)
                .run_days
                .iter()
                .map(|day| names::weekday_name(*day).to_string())
                .collect(),
        ),
        long_run_day: Some(names::weekday_name(spec.long_run_day).to_string()),
        revised_from,
        post_race_volume: matches!(spec.goal, PlanGoal::PostRace { .. })
            .then(|| spec.current_volume),
        // Zero records that the past-year peak was considered even when none was found.
        build_peak_week: Some(spec.basis.peak_week.unwrap_or(0.0)),
        paces_estimated: spec.anchor_estimated,
        fitness_anchor: spec.anchor.as_ref().map(|anchor| FitnessAnchorRecord {
            source: names::anchor_source_name(anchor.source).to_string(),
            date: anchor.date.format("%Y-%m-%d").to_string(),
            distance_meters: anchor.distance_m,
            time_seconds: anchor.time_sec,
            vdot: spec.anchor_vdot,
            activity_id: anchor.activity_id.clone(),
            projected: spec.anchor_projected,
        }),
        // Miles stay unstated for compatibility with existing records.
        distance_unit: (spec.distance_unit != DistanceUnit::MI)
            .then(|| names::distance_unit_name(spec.distance_unit).to_string()),
        // Generated plans count running distance without walks.
        walks_counted: Some(false),
        ..PlanRecord::default()
    };
    plan_intent_mapping::with_intent(&record, &plan.intent, &spec.availability.limited_spans())
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;
    use runningcoach_domain::anchor::{anchor_vdot, AnchorCandidate, AnchorSource};
    use runningcoach_domain::availability::{Availability, DayAvailability};
    use runningcoach_domain::constants::METERS_PER_MILE;
    use runningcoach_domain::plan_availability::PlanAvailability;
    use runningcoach_domain::plan_generator::{FRI, SUN};
    use runningcoach_domain::plan_spec::PlanSpec;
    use runningcoach_domain::progression_rule::ProgressionBasis;
    use runningcoach_domain::training_method::{DanielsMethod, TrainingMethod};
    use std::collections::{BTreeMap, BTreeSet, HashMap};

    fn d(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).expect("a real date")
    }

    /// Mirrors `GeneratedPlanRecordMappingTest.kt`.
    #[test]
    fn records_generated_plan_identity_and_safety_intent() {
        let start = d(2026, 3, 9);
        let goal = PlanGoal::Race {
            date: d(2026, 5, 23),
            distance_m: 10_000.0,
        };
        let volume = 40.0 * METERS_PER_MILE;
        let anchor = AnchorCandidate {
            source: AnchorSource::Manual,
            date: d(2026, 3, 1),
            distance_m: 5000.0,
            time_sec: 1200.0,
            activity_id: None,
        };
        let anchor_vdot = anchor_vdot(&anchor);
        let weeks = goal.weeks(start);
        let spec = PlanSpec::new(
            "Synthetic plan".to_string(),
            TrainingMethod::Daniels(DanielsMethod::default()),
            start,
            goal,
            weeks,
            5,
            BTreeSet::new(),
            SUN,
            volume * 1.5,
            anchor_vdot,
            volume,
            ProgressionBasis {
                current_volume: Some(volume),
                ..Default::default()
            },
        );
        let spec = PlanSpec {
            anchor: Some(anchor),
            availability: PlanAvailability {
                days: HashMap::from([(
                    d(2026, 3, 17),
                    DayAvailability {
                        availability: Availability::Unavailable,
                        cap_sec: None,
                    },
                )]),
                ..Default::default()
            },
            limited_weekdays: BTreeMap::from([(FRI, Some(2400))]),
            distance_unit: DistanceUnit::KM,
            ..spec
        };
        let plan = plan_generator::generate(&spec).expect("a plan");
        let record = plan_record(&plan, 100, "owner", "athlete", Some(99));

        assert_eq!(record.folder_id, 100);
        assert_eq!(record.owner_id, "owner");
        assert_eq!(record.athlete_id, "athlete");
        assert_eq!(record.origin, plan_origin::GENERATED);
        assert_eq!(record.requested_start_date.as_deref(), Some("2026-03-09"));
        assert_eq!(record.race_date.as_deref(), Some("2026-05-23"));
        assert_eq!(record.distance_unit.as_deref(), Some("KM"));
        assert_eq!(record.revised_from, Some(99));
        assert_eq!(record.walks_counted, Some(false));
        assert_eq!(
            record
                .fitness_anchor
                .as_ref()
                .map(|anchor| anchor.source.as_str()),
            Some("MANUAL")
        );
        assert_eq!(
            record
                .fitness_anchor
                .as_ref()
                .map(|anchor| anchor.date.as_str()),
            Some("2026-03-01")
        );
        assert_eq!(
            record.fitness_anchor.as_ref().map(|anchor| anchor.vdot),
            Some(plan.spec.anchor_vdot)
        );
        assert!(record
            .stretches
            .iter()
            .any(|stretch| stretch.first == "2026-03-17" && stretch.availability == "UNAVAILABLE"));
        assert_eq!(
            record.limited_weekdays,
            indexmap::IndexMap::from([("FRIDAY".to_string(), Some(2400))])
        );
        assert!(!record.external());
    }
}
