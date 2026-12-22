//! Mirrors `NonRacePlanTest.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{NaiveDate, Weekday};

use crate::anchor::AnchorCandidate;
use crate::constants::TEN_K_M;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_goal::RecoveryRace;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator;
use crate::plan_type::PlanType;
use crate::training_method::TrainingMethod;

/// `PlanFixtures.request`'s named arguments at their Kotlin defaults, so a mirror names only the ones its Kotlin
/// call names; [`Req::build`] calls [`plan_fixtures::request`].
#[derive(Clone)]
pub(super) struct Req {
    pub method: TrainingMethod,
    pub weeks: i32,
    pub runs_per_week: i32,
    pub unavailable_days: BTreeSet<Weekday>,
    pub long_run_day: Weekday,
    pub race_distance_m: f64,
    pub race_day: Weekday,
    pub ceiling: Option<f64>,
    pub anchor: Option<AnchorCandidate>,
    pub current_volume: Option<f64>,
    pub recent_longest_run: Option<f64>,
    pub down_week_every: Option<i32>,
    pub availability: PlanAvailability,
    pub limited_weekdays: BTreeMap<Weekday, Option<i32>>,
    pub plan_type: PlanType,
    pub base_weeks: Option<i32>,
    pub post_race: Option<RecoveryRace>,
    pub v_race: Option<f64>,
}

impl Req {
    pub fn new(method: &TrainingMethod) -> Req {
        Req {
            method: method.clone(),
            weeks: 12,
            runs_per_week: 5,
            unavailable_days: BTreeSet::new(),
            long_run_day: Weekday::Sun,
            race_distance_m: TEN_K_M,
            race_day: Weekday::Sat,
            ceiling: Some(plan_fixtures::GENEROUS_CEILING),
            anchor: Some(plan_fixtures::five_k_anchor()),
            current_volume: Some(plan_fixtures::GENEROUS_CEILING),
            recent_longest_run: None,
            down_week_every: None,
            availability: PlanAvailability::none(),
            limited_weekdays: BTreeMap::new(),
            plan_type: PlanType::Race,
            base_weeks: None,
            post_race: None,
            v_race: None,
        }
    }

    pub fn build(&self) -> PlanRequest {
        plan_fixtures::request(
            &self.method,
            self.weeks,
            self.runs_per_week,
            &self.unavailable_days,
            self.long_run_day,
            self.race_distance_m,
            self.race_day,
            self.ceiling,
            self.anchor.clone(),
            self.current_volume,
            self.recent_longest_run,
            self.down_week_every,
            &self.availability,
            &self.limited_weekdays,
            self.plan_type,
            self.base_weeks,
            self.post_race.clone(),
            self.v_race,
        )
    }
}

/// `PlanFixtures.postRaceRequest` with its Kotlin defaults: the default start, 5 runs, the race the day before.
pub(super) fn post_race_request(method: &TrainingMethod, distance_m: f64) -> PlanRequest {
    let start = plan_request_validator::default_start_date(plan_fixtures::today());
    post_race_request_at(method, distance_m, start, 5, start - chrono::Duration::days(1))
}

/// `PlanFixtures.postRaceRequest` with every argument given.
pub(super) fn post_race_request_at(
    method: &TrainingMethod,
    distance_m: f64,
    start: NaiveDate,
    runs_per_week: i32,
    race_date: NaiveDate,
) -> PlanRequest {
    plan_fixtures::post_race_request(method, distance_m, start, runs_per_week, race_date)
}
