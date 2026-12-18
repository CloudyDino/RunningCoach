//! CalendarWorkouts.kt — the athlete's run workouts on the calendar that are not part of a plan.
//!
//! Reads the ad-hoc schedule ([CalendarSchedule]) the calendar checks edit: the loose calendar
//! workouts (no plan link, not mapped to a moved workout), dated from the Monday of the first
//! run, classified under the athlete's method so their load and share can be judged beside the
//! fixed plan workouts. Mirrors `CalendarWorkouts.kt` exactly.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::{monday_on_or_before, week_index_from};
use crate::constants::{DAYS_PER_WEEK, RUN_TYPES};
use crate::date_stretch::{days_between_long, DateStretch};
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::revisable::Revisable;
use crate::training_method::{MethodBands, TrainingMethod};
use crate::workout_classifier::classify_calendar;
use crate::workout_model::{DistanceUnit, WorkoutDoc};

/// The workouts of [CalendarSchedule] the checks read but never edit, dated from the Monday of the
/// first of them.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarSchedule {
    pub plan: AnalysedPlan,
    /// The plan workout ids the checks may edit: loose calendar workouts that are not races.
    pub loose: BTreeSet<i64>,
    /// How many loose workouts run from today on, read or not.
    pub upcoming: i32,
    /// The upcoming loose workouts whose steps could not be read; left out rather than guessed at.
    pub unreadable: Vec<CalendarEvent>,
    /// The week indexes of `plan` the list wholly covers with every run read, whose volume and
    /// share are judged.
    pub whole_weeks: BTreeSet<i32>,
    /// The athlete's races (RACE_A/B/C events of a run type or none) by date from `plan`'s start:
    /// hard days, not load.
    pub races: BTreeMap<NaiveDate, String>,
}

impl CalendarSchedule {
    /// The workouts of `plan` the checks read but never edit.
    pub fn fixed(&self) -> BTreeSet<i64> {
        self.plan
            .workouts
            .iter()
            .map(|w| w.workout.id)
            .filter(|id| !self.loose.contains(id))
            .collect()
    }

    /// The analysis input for this schedule (`RulesEngine.analyseCalendar`): the athlete's history
    /// and spans as `history`, the plan analysis's input, read them; this schedule in the plan's
    /// place with no plan intent, record, goal or race, held to `ceiling` at the runs per week of
    /// its busiest week, as an external plan is; its workouts but the loose ones are load the rules
    /// never edit. Only its `whole_weeks` are judged for volume and share, its over-long runs chain
    /// as cut, beside the applied plan each plan week is held to `plan_limits` (the plan's own rule
    /// 1 limits), and its `races` are hard days.
    pub fn analysis_input(
        &self,
        history: &AnalysisInput,
        ceiling: Option<f64>,
        plan_limits: &BTreeMap<NaiveDate, f64>,
    ) -> AnalysisInput {
        let mut input = history.clone();
        input.plan = Some(self.plan.clone());
        input.method_known = true;
        input.runs_per_week = (0..self.plan.week_count())
            .map(|i| self.plan.week(i).len() as i32)
            .max()
            .unwrap_or(1)
            .max(1);
        input.volume_ceiling = ceiling;
        input.race_date = None;
        input.completed_workouts = Vec::new();
        input.fully_labelled = true;
        input.plan_basis = None;
        input.goal_time_sec = None;
        input.goal_before_layoff = None;
        input.plan_intent = PlanIntent::NONE;
        input.revisable = Revisable::NotBuiltHere;
        input.realign_input = None;
        input.accepted_deviations = Vec::new();
        input.fixed_workout_ids = self.fixed();
        input.judged_weeks = Some(self.whole_weeks.clone());
        input.plan_week_limits = plan_limits.clone();
        input.chains_per_run = true;
        input.race_days = self.races.clone();
        input
    }
}

/// Reads the athlete's calendar workouts that are not part of a plan (DOMAIN "Calendar workouts").
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CalendarWorkouts;

impl CalendarWorkouts {
    /// The id of the folder a [CalendarSchedule] is dated in: no intervals.icu folder has it.
    pub const FOLDER_ID: i64 = -1;

    const FOLDER_NAME: &'static str = "Calendar workouts";

    const RACE_CATEGORIES: [&'static str; 3] = [
        CalendarEvent::RACE_A,
        CalendarEvent::RACE_B,
        CalendarEvent::RACE_C,
    ];

    /// Whether `event` is a loose calendar workout: a WORKOUT event of a run type ([RUN_TYPES])
    /// with no plan link, that no plan record maps to a moved workout of its plan (`planned`).
    pub fn is_loose(event: &CalendarEvent, planned: &BTreeSet<i64>) -> bool {
        Self::is_run(event)
            && event.plan_folder_id.is_none()
            && event.plan_workout_id.is_none()
            && !planned.contains(&event.id)
    }

    /// Whether `doc` can be read: it has steps, each with a duration or a distance.
    pub fn is_readable(doc: Option<&WorkoutDoc>) -> bool {
        let leaves: Vec<_> = doc.map(|d| d.leaves()).unwrap_or_default();
        !leaves.is_empty()
            && leaves
                .iter()
                .all(|l| l.duration_sec.is_some() || l.distance_m.is_some())
    }

    /// The [CalendarSchedule] of `events`, from the Monday on or before `today` to `last` and
    /// dated from the week of the first run among them, classified under `method` at `bands` (the
    /// athlete's current fitness, null without one) in `unit`; null when no loose workout is dated
    /// from `today` to `last`. `planned` are the events a plan record maps to its moved workouts.
    /// A loose workout named or labelled a race, or dated on one of the athlete's race events'
    /// days, is that race: counted as races are, and never edited.
    #[allow(clippy::type_complexity)]
    pub fn schedule(
        events: &[CalendarEvent],
        today: NaiveDate,
        last: NaiveDate,
        planned: &BTreeSet<i64>,
        method: &TrainingMethod,
        bands: Option<&MethodBands>,
        unit: DistanceUnit,
    ) -> Option<CalendarSchedule> {
        let today_monday = monday_on_or_before(today);
        let runs: Vec<CalendarEvent> = events
            .iter()
            .filter(|e| Self::is_run(e) && e.date >= today_monday && e.date <= last)
            .cloned()
            .collect();
        let loose: Vec<CalendarEvent> = runs
            .iter()
            .filter(|e| Self::is_loose(e, planned))
            .cloned()
            .collect();
        let upcoming: Vec<CalendarEvent> =
            loose.iter().filter(|e| e.date >= today).cloned().collect();
        if upcoming.is_empty() {
            return None;
        }
        // From the week of the first run, so a week with none before it never stands as the level
        // rule 1 rises from.
        let start = monday_on_or_before(runs.iter().map(|e| e.date).min()?);
        let mut readable: Vec<CalendarEvent> = runs
            .iter()
            .filter(|e| Self::is_readable(e.doc.as_ref()))
            .cloned()
            .collect();
        readable.sort_by_key(|e| (e.date, e.id));
        let workouts: Vec<PlanWorkout> = readable
            .iter()
            .map(|e| PlanWorkout {
                id: e.id,
                folder_id: Self::FOLDER_ID,
                day: days_between_long(start, e.date) as i32,
                name: e.name.clone(),
                description: e.description.clone(),
                doc: e.doc.clone(),
            })
            .collect();
        let mut races: BTreeMap<NaiveDate, String> = BTreeMap::new();
        for e in events {
            if Self::RACE_CATEGORIES.contains(&e.category.as_str())
                && (e.r#type.is_none()
                    || e.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t)))
                && e.date >= start
                && e.date <= last
            {
                races.insert(e.date, e.name.clone());
            }
        }
        let race_days: BTreeSet<NaiveDate> = races.keys().copied().collect();
        let folder = FolderSnapshot {
            id: Self::FOLDER_ID,
            name: Self::FOLDER_NAME.to_string(),
            start_date: Some(start),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let plan = classify_calendar(&folder, &workouts, method, bands, unit, &race_days);
        let loose_ids: BTreeSet<i64> = loose.iter().map(|e| e.id).collect();
        let editable: BTreeSet<i64> = plan
            .workouts
            .iter()
            .filter(|w| loose_ids.contains(&w.workout.id) && w.kind != WorkoutKind::Race)
            .map(|w| w.workout.id)
            .collect();
        let span = Self::span(
            upcoming.iter().map(|e| e.date).min()?,
            upcoming.iter().map(|e| e.date).max()?,
            today,
        );
        let unread_weeks: BTreeSet<i32> = runs
            .iter()
            .filter(|e| !Self::is_readable(e.doc.as_ref()))
            .map(|e| week_index_from(start, e.date))
            .collect();
        let last_week = week_index_from(start, last);
        let whole: BTreeSet<i32> = (0..=last_week)
            .filter(|&i| {
                let monday = start + Duration::weeks(i as i64);
                monday >= span.first
                    && monday + Duration::days(DAYS_PER_WEEK - 1) <= span.last
                    && !unread_weeks.contains(&i)
            })
            .collect();
        let unreadable: Vec<CalendarEvent> = upcoming
            .iter()
            .filter(|e| !Self::is_readable(e.doc.as_ref()))
            .cloned()
            .collect();
        Some(CalendarSchedule {
            plan,
            loose: editable,
            upcoming: upcoming.len() as i32,
            unreadable,
            whole_weeks: whole,
            races,
        })
    }

    /// The days a list of workouts from `first` to `last` covers, read from today `today`: from
    /// `first`, or its week's Monday when that is today or later (the list opens its week with
    /// rest), through as many whole 7-day periods as reach `last`. A weekly list (Monday to Sunday,
    /// or with its weekend free) covers its weeks, and one written for "the next 7 days" from a
    /// Thursday covers no whole calendar week, so neither of its partial weeks is judged as whole.
    pub fn span(first: NaiveDate, last: NaiveDate, today: NaiveDate) -> DateStretch {
        let monday = monday_on_or_before(first);
        let start = if monday >= today { monday } else { first };
        let periods = days_between_long(start, last) / DAYS_PER_WEEK + 1;
        DateStretch::new(start, start + Duration::days(periods * DAYS_PER_WEEK - 1))
    }

    fn is_run(event: &CalendarEvent) -> bool {
        event.category == CalendarEvent::WORKOUT
            && event
                .r#type
                .as_deref()
                .is_some_and(|t| RUN_TYPES.contains(&t))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn span_from_thursday_starts_at_thursday() {
        // A Thursday-to-Wednesday list ("the next 7 days") opens mid-week, so its Monday is before
        // today and the stretch starts at the Thursday; it covers one 7-day period.
        let thu = NaiveDate::from_ymd_opt(2026, 12, 3).unwrap(); // Thursday
        let wed = thu + Duration::days(6);
        let span = CalendarWorkouts::span(thu, wed, thu);
        assert_eq!(span.first, thu);
        assert_eq!(span.last, wed);
        assert_eq!(span.days(), 7);
    }

    #[test]
    fn span_from_monday_starts_at_monday() {
        let mon = NaiveDate::from_ymd_opt(2026, 12, 7).unwrap(); // Monday
        let sun = mon + Duration::days(6);
        let span = CalendarWorkouts::span(mon, sun, mon);
        assert_eq!(span.first, mon);
        assert_eq!(span.last, sun);
        assert_eq!(span.days(), 7);
    }
}
