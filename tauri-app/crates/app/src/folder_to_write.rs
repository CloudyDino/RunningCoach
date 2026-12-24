//! A reviewed plan folder and the exact requests that may be written for it.

use std::sync::Arc;

use chrono::NaiveDate;
use runningcoach_data::maybe_send::SharedFn;
use runningcoach_data::preference_records::PlanRecord;
use runningcoach_domain::accepted_deviation::AcceptedDeviation;
use runningcoach_domain::folder_workout::FolderWorkout;
use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::training_method::TrainingMethod;

#[derive(Clone)]
pub struct FolderToWrite {
    pub name: String,
    pub folder_start: NaiveDate,
    pub start_date: NaiveDate,
    pub workouts: Vec<FolderWorkout>,
    pub method: TrainingMethod,
    pub race_date: Option<NaiveDate>,
    pub record: Arc<SharedFn<i64, PlanRecord>>,
    pub starting_ctl: Option<i32>,
    pub starting_atl: Option<i32>,
    pub deviations: Vec<(usize, AcceptedDeviation)>,
    pub deviation_slots: std::collections::BTreeMap<i64, usize>,
}

impl FolderToWrite {
    pub fn generated(
        plan: &GeneratedPlan,
        owner_id: impl Into<String>,
        athlete_id: impl Into<String>,
        starting_fitness: Option<f64>,
        starting_fatigue: Option<f64>,
    ) -> Self {
        let plan = plan.clone();
        let owner_id = owner_id.into();
        let athlete_id = athlete_id.into();
        let spec = plan.spec.clone();
        let name = spec.name.clone();
        let folder_start = spec.folder_start();
        let start_date = spec.start_date;
        let method = spec.method.clone();
        let race_date = spec.race_date();
        let workouts = plan.folder_workouts();
        let record_plan = plan.clone();
        Self {
            name,
            folder_start,
            start_date,
            workouts,
            method,
            race_date,
            record: Arc::new(move |folder_id| {
                crate::dto_mapping::plan_record(
                    &record_plan,
                    folder_id,
                    &owner_id,
                    &athlete_id,
                    None,
                )
            }),
            starting_ctl: rounded_fitness(starting_fitness),
            starting_atl: rounded_fitness(starting_fatigue),
            deviations: Vec::new(),
            deviation_slots: std::collections::BTreeMap::new(),
        }
    }

    pub fn record(&self, folder_id: i64) -> PlanRecord {
        (self.record)(folder_id)
    }
}

fn rounded_fitness(value: Option<f64>) -> Option<i32> {
    value
        .filter(|value| value.is_finite() && *value >= 0.0)
        .map(runningcoach_domain::num::kotlin_round)
        .and_then(|value| i32::try_from(value as i64).ok())
}
