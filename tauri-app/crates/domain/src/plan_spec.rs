//! A validated request: `start_date` is the athlete's first day, `weeks` counts from `folder_start` through race
//! week, or through the last full week of a plan without a race; `anchor_vdot` sets every band. Ported from
//! `PlanSpec.kt`.
//!
//! Kotlin's `taper`/`taperBasis` are `by lazy`; here they recompute per call. That is correct (the recursion
//! terminates because the `taper_load = 0.0` copy short-circuits `taper_basis`) but slower for a load-following
//! taper — see DECISIONS.md.

use chrono::{Datelike, NaiveDate};
use std::collections::{BTreeMap, BTreeSet};

use crate::anchor::AnchorCandidate;
use crate::calendar_math;
use crate::hard_days;
use crate::plan_availability::PlanAvailability;
use crate::plan_generator::DayNum;
use crate::plan_goal::PlanGoal;
use crate::progression_rule::{self, ProgressionBasis};
use crate::taper_shape::TaperShape;
use crate::training_method::TrainingMethod;
use crate::workout_model::DistanceUnit;

#[derive(Debug, Clone, PartialEq)]
pub struct PlanSpec {
    pub name: String,
    pub method: TrainingMethod,
    pub start_date: NaiveDate,
    pub goal: PlanGoal,
    pub weeks: i32,
    pub runs_per_week: i32,
    pub unavailable_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
    pub volume_ceiling: f64,
    pub anchor_vdot: f64,
    pub current_volume: f64,
    pub basis: ProgressionBasis,
    pub goal_time_sec: Option<i32>,
    pub down_week_every: Option<i32>,
    pub availability: PlanAvailability,
    pub limited_weekdays: BTreeMap<u32, Option<i32>>,
    /// The weekly volume a load-following taper is sized from instead of the plan's peak (0: the shortest taper);
    /// None for the peak.
    pub taper_load: Option<f64>,
    pub built_on: Option<NaiveDate>,
    pub anchor_estimated: bool,
    pub anchor_projected: bool,
    pub anchor: Option<AnchorCandidate>,
    pub distance_unit: DistanceUnit,
    pub build_hold_weeks: i32,
}

impl PlanSpec {
    /// Kotlin's constructor: the twelve required fields, with the defaulted ones at their Kotlin defaults.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        name: String,
        method: TrainingMethod,
        start_date: NaiveDate,
        goal: PlanGoal,
        weeks: i32,
        runs_per_week: i32,
        unavailable_days: BTreeSet<DayNum>,
        long_run_day: DayNum,
        volume_ceiling: f64,
        anchor_vdot: f64,
        current_volume: f64,
        basis: ProgressionBasis,
    ) -> PlanSpec {
        PlanSpec {
            name,
            method,
            start_date,
            goal,
            weeks,
            runs_per_week,
            unavailable_days,
            long_run_day,
            volume_ceiling,
            anchor_vdot,
            current_volume,
            basis,
            goal_time_sec: None,
            down_week_every: None,
            availability: PlanAvailability::none(),
            limited_weekdays: BTreeMap::new(),
            taper_load: None,
            built_on: None,
            anchor_estimated: false,
            anchor_projected: false,
            anchor: None,
            distance_unit: DistanceUnit::MI,
            build_hold_weeks: progression_rule::BUILD_HOLD_WEEKS,
        }
    }

    /// The goal race's day, None for a plan without a race.
    pub fn race_date(&self) -> Option<NaiveDate> {
        match &self.goal {
            PlanGoal::Race { date, .. } => Some(*date),
            _ => None,
        }
    }

    /// The Monday on or before `start_date`: intervals.icu dates every plan workout from it (SPEC AC 129).
    pub fn folder_start(&self) -> NaiveDate {
        calendar_math::monday_on_or_before(self.start_date)
    }

    /// 1 when `start_date` is not a Monday, so week 0 is a partial lead-in before full week 1, else 0 (AC 144).
    pub fn lead_in_weeks(&self) -> i32 {
        calendar_math::lead_in_weeks(self.folder_start(), Some(self.start_date))
    }

    /// Full weeks F, race week included.
    pub fn full_weeks(&self) -> i32 {
        self.weeks - self.lead_in_weeks()
    }

    /// The race plan's taper, as its method gives it for the race distance and the peak it tapers from and the race's
    /// weekday; None for a plan without a race. A load-following taper is sized from the peak of this plan built
    /// with the shortest taper, race week alone.
    pub fn taper(&self) -> Option<TaperShape> {
        let PlanGoal::Race { date, distance_m } = &self.goal else {
            return None;
        };
        let shape = self.method.taper_shape(*distance_m, self.taper_basis());
        Some(shape.for_race_on(
            date.weekday(),
            hard_days::long_run_window(&self.method, Some(&shape.race_week)),
        ))
    }

    /// The weekly volume `taper` is sized from: `taper_load` when set, else as `taper` says.
    fn taper_basis(&self) -> f64 {
        if let Some(load) = self.taper_load {
            return load;
        }
        if let PlanGoal::Race { distance_m, .. } = &self.goal {
            if self.method.taper_follows_load(*distance_m) {
                let copy = PlanSpec {
                    taper_load: Some(0.0),
                    ..self.clone()
                };
                return crate::plan_generator::peak_volume(&copy);
            }
        }
        self.current_volume
    }

    /// This spec with its `taper` kept whatever else a copy of it changes, as its ceiling: the plan it builds keeps
    /// its shape.
    pub fn with_taper_kept(&self) -> PlanSpec {
        let race_follows = match &self.goal {
            PlanGoal::Race { distance_m, .. } => self.method.taper_follows_load(*distance_m),
            _ => false,
        };
        if self.taper_load.is_none() && race_follows {
            PlanSpec {
                taper_load: Some(self.taper_basis()),
                ..self.clone()
            }
        } else {
            self.clone()
        }
    }

    /// Build weeks B ([crate::plan_type::PlanType::build_weeks]).
    pub fn build_weeks(&self) -> i32 {
        self.goal.r#type().build_weeks(
            self.full_weeks(),
            self.taper().map(|t| t.weeks() as i32).unwrap_or(0),
        )
    }

    /// The plan's last day: race day, a Post-race plan's last recovery day (AC 128), or the Sunday of the last full
    /// week of any other plan without a race.
    pub fn end_date(&self) -> NaiveDate {
        self.goal.last_day(self.start_date)
    }

    /// The week index, in weeks from `folder_start`, of full week `full_week` (week 1 is the first).
    pub fn week_index(&self, full_week: i32) -> i32 {
        self.lead_in_weeks() + full_week - 1
    }

    /// The full-week number of the week `index` weeks from `folder_start`; None for the partial lead-in week.
    pub fn full_week_of(&self, index: i32) -> Option<i32> {
        let full_week = index + 1 - self.lead_in_weeks();
        if full_week >= 1 {
            Some(full_week)
        } else {
            None
        }
    }

    /// The week index of the peak, full week B.
    pub fn peak_week_index(&self) -> i32 {
        self.week_index(self.build_weeks())
    }
}
