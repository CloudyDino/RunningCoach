//! The plan builder's non-blocking notes, each shown as it is — PlanNotes.kt.
//!
//! `race_day_inside`, `race_day_note` and `hand_off` delegate to [calendar_plan_notes]; only
//! `long_run_start` is new here.

use chrono::NaiveDate;

use crate::calendar_plan_notes;
use crate::calendar_span::CalendarSpan;
use crate::hard_days::WorkoutKind;
use crate::plan_generator::GeneratedPlan;
use crate::plan_type::PlanType;
use crate::progression_rule;

/// An UNAVAILABLE span covering a Race plan's race day, which stays on race day (SPEC AC 26, 27, 211).
pub fn race_day_inside(span: &CalendarSpan) -> String {
    calendar_plan_notes::race_day_inside(span)
}

/// The race-day note for a Race plan racing on `race_date`: [race_day_inside] the first UNAVAILABLE
/// span of `spans` covering it, the plan builder's and the Realign card's (SPEC AC 211, 230); null
/// when none does.
pub fn race_day_note(spans: &[CalendarSpan], race_date: NaiveDate) -> Option<String> {
    calendar_plan_notes::race_day_note(spans, race_date)
}

/// The note when `plan`, a Race or Base plan, starts its long runs below the runner's recent longest
/// run (QA-27): the generator starts conservatively, from the per-run baseline, and builds up, so full
/// week 1's longest run may be well under the longest of the last 4 weeks. Null when it is not, by
/// more than the rounding tolerance, or the basis has no recent longest run. The figure reads by
/// `format`.
pub fn long_run_start(plan: &GeneratedPlan, format: &dyn Fn(f64) -> String) -> Option<String> {
    if plan.intent.plan_type != PlanType::Race && plan.intent.plan_type != PlanType::Base {
        return None;
    }
    let recent = plan.spec.basis.recent_longest_run?;
    let week1 = plan.weeks.iter().find(|w| w.full_week == Some(1))?.index;
    let longest = plan
        .workouts
        .iter()
        .filter(|w| w.week_index == week1 && w.kind != WorkoutKind::Race)
        .map(|w| w.volume)
        .reduce(|a, b| if b > a { b } else { a })?;
    if longest >= recent - progression_rule::rounding_tolerance(plan.spec.method.volume_unit()) {
        return None;
    }
    Some(format!(
        "Long runs start below your recent {} and build up.",
        format(recent)
    ))
}

/// The hand-off notice after a recovery whose last day is `last_recovery_day` (SPEC AC 130).
pub fn hand_off(last_recovery_day: NaiveDate) -> String {
    calendar_plan_notes::hand_off(last_recovery_day)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::METERS_PER_MILE;
    use crate::plan_generator::{self, SUN};
    use crate::plan_goal::PlanGoal;
    use crate::plan_spec::PlanSpec;
    use crate::progression_rule::ProgressionBasis;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::volume_format::format_volume;
    use crate::workout_model::DistanceUnit;
    use std::collections::BTreeSet;

    #[test]
    fn long_run_note_respects_the_plan_type_and_recent_longest_run() {
        let start = NaiveDate::from_ymd_opt(2027, 3, 1).expect("a valid date");
        let goal = PlanGoal::Base { weeks: 10 };
        let spec = PlanSpec::new(
            "Synthetic plan".to_string(),
            TrainingMethod::Daniels(DanielsMethod::default()),
            start,
            goal,
            goal.weeks(start),
            3,
            BTreeSet::new(),
            SUN,
            15.0 * METERS_PER_MILE,
            40.0,
            6.0 * METERS_PER_MILE,
            ProgressionBasis {
                current_volume: Some(6.0 * METERS_PER_MILE),
                recent_longest_run: Some(20.0 * METERS_PER_MILE),
                ..ProgressionBasis::default()
            },
        );
        let plan = plan_generator::generate(&spec).expect("a synthetic plan generates");
        let format = |volume: f64| format_volume(&spec.method, volume, DistanceUnit::MI);
        assert_eq!(
            long_run_start(&plan, &format),
            Some("Long runs start below your recent 20.0 mi and build up.".to_string())
        );
        let mut maintenance = plan.clone();
        maintenance.intent.plan_type = PlanType::Maintenance;
        assert_eq!(long_run_start(&maintenance, &format), None);
        let mut no_recent = plan.clone();
        no_recent.spec.basis.recent_longest_run = None;
        assert_eq!(long_run_start(&no_recent, &format), None);
    }
}
