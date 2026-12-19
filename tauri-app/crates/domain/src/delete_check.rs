//! What deleting a plan workout is checked against, before anything is written — DeleteCheck.kt.
//! Kotlin's `object DeleteCheck` becomes this module's free function.

use chrono::NaiveDate;
use std::collections::BTreeSet;

use crate::calendar_math::monday_on_or_before;
use crate::hard_days::WorkoutKind;
use crate::move_check::{self, MoveViolation, MoveWeekVolume, RuleTableInput};
use crate::plan_intent::PlanIntent;
use crate::progression_rule::ProgressionBasis;
use crate::workout_model::VolumeUnit;

/// What deleting plan workout `workout_id` of `plan` is checked against (availability SPEC AC 80,
/// 81, 87–90): the athlete's `today` and whether they have completed a run today
/// (`completed_run_today`); the plan's `race_date`, stored `intent` and whether its record is
/// `external`; and what its rule-table checks hold it to, as a move's are: `runs_per_week`, the
/// `effective_ceiling` and the progression `basis`.
#[derive(Debug, Clone)]
pub struct DeleteCheckInput {
    pub plan: crate::analysed_plan::AnalysedPlan,
    pub workout_id: i64,
    pub today: NaiveDate,
    pub completed_run_today: bool,
    pub race_date: Option<NaiveDate>,
    pub intent: PlanIntent,
    pub external: bool,
    pub runs_per_week: i32,
    pub effective_ceiling: Option<f64>,
    pub basis: ProgressionBasis,
}

/// A deletion's verdict: the `hard_blocks` that forbid it, the planned volume of the workout's
/// Monday–Sunday week with and without it (`week_volume`, in `volume_unit`; null when the workout
/// is not in the plan), and each plan-check rule finding the plan without it has that the plan with
/// it does not (`violations`). A violation only warns: the user deletes anyway, and it is stored as
/// accepted for the workout in `MoveViolation.workout_ids` (AC 110).
#[derive(Debug, Clone)]
pub struct DeleteCheckResult {
    pub hard_blocks: Vec<String>,
    pub week_volume: Option<MoveWeekVolume>,
    pub violations: Vec<MoveViolation>,
    pub volume_unit: VolumeUnit,
}

/// Checks the deletion of one plan workout before anything is written (availability SPEC AC
/// 87–90). Pure.
pub fn check(input: &DeleteCheckInput) -> DeleteCheckResult {
    let unit = input.plan.method.volume_unit();
    // Both plans are classified alike, so only the deletion separates their findings.
    let workouts: Vec<_> = input
        .plan
        .workouts
        .iter()
        .map(|cw| cw.workout.clone())
        .collect();
    let current = move_check::reclassify(&input.plan, &workouts, input.race_date, input.external);
    let Some(target) = current
        .workouts
        .iter()
        .find(|cw| cw.workout.id == input.workout_id)
    else {
        return DeleteCheckResult {
            hard_blocks: vec![move_check::NOT_IN_PLAN.to_string()],
            week_volume: None,
            violations: Vec::new(),
            volume_unit: unit,
        };
    };
    let mut blocks: Vec<String> = Vec::new();
    if target.date < input.today {
        blocks.push(move_check::PAST.to_string());
    }
    if target.kind == WorkoutKind::Race {
        blocks.push(move_check::RACE_FIXED.to_string());
    }
    if input.completed_run_today && target.date == input.today {
        blocks.push(move_check::RAN_TODAY.to_string());
    }
    // Kotlin filters by reference identity (`it !== target`); ids are unique in a plan, so the id
    // comparison excludes exactly the target, per the repo's standing convention.
    let without_workouts: Vec<_> = current
        .workouts
        .iter()
        .filter(|cw| cw.workout.id != target.workout.id)
        .map(|cw| cw.workout.clone())
        .collect();
    let without = move_check::reclassify(
        &input.plan,
        &without_workouts,
        input.race_date,
        input.external,
    );
    let rules = RuleTableInput {
        today: input.today,
        runs_per_week: input.runs_per_week,
        effective_ceiling: input.effective_ceiling,
        race_date: input.race_date,
        basis: input.basis.clone(),
        external: input.external,
        intent: input.intent.clone(),
    };
    let target_date = target.date;
    let violations = move_check::new_findings(&rules, &current, &without, &|finding, detail| {
        // Stored for one workout: one the finding is about; else, for a finding about no workout,
        // one of its week, or, for one on the plan as a whole (rule 5's), the plan's next after the
        // deleted one, so every listed finding is stored (AC 110, COR-2) and answers for its
        // findings that name no workout (PlanDeviations.acknowledges).
        let week: Vec<_> = without
            .workouts
            .iter()
            .filter(|cw| finding.week_monday == Some(monday_on_or_before(cw.date)))
            .collect();
        let slot = week
            .first()
            .copied()
            .or_else(|| without.workouts.iter().find(|cw| cw.date >= target_date))
            .or_else(|| without.workouts.last());
        let mut result = BTreeSet::new();
        let id = detail
            .workouts
            .keys()
            .next()
            .copied()
            .or_else(|| slot.map(|s| s.workout.id));
        if let Some(id) = id {
            result.insert(id);
        }
        result
    });
    let monday = monday_on_or_before(target.date);
    DeleteCheckResult {
        hard_blocks: blocks,
        week_volume: Some(MoveWeekVolume {
            monday,
            before: move_check::volume_in_week_of(&current, monday),
            after: move_check::volume_in_week_of(&without, monday),
        }),
        violations,
        volume_unit: unit,
    }
}
