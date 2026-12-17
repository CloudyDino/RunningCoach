//! Read stored levels or derive them from the progression basis for the plan's full weeks —
//! PlanLevelsCore.kt.

use crate::plan_intent::PlanIntent;
use crate::progression_rule;
use crate::training_method::TrainingMethod;
use crate::week_levels::WeekLevels;
use crate::workout_model::PaceBand;

/// Read stored levels or derive them from the progression basis for the plan's full weeks.
pub fn plan_levels_core(
    intent: &PlanIntent,
    basis: Option<&crate::progression_rule::ProgressionBasis>,
    runs_per_week: i32,
    method: &TrainingMethod,
    easy_pace: Option<PaceBand>,
    week_count: i32,
    lead_in_weeks: i32,
) -> Option<WeekLevels> {
    if let Some(levels) = &intent.levels {
        return Some(levels.clone());
    }
    let current = basis?.current_volume?;
    let step =
        progression_rule::per_session_step(method.volume_unit(), easy_pace.map(|p| p.fast_sec_per_mi));
    let full_weeks = (week_count - lead_in_weeks).max(1);
    Some(WeekLevels::new(
        current,
        progression_rule::levels(current, runs_per_week, step, full_weeks),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::training_method::DanielsMethod;

    /// Mirrors `PlanLevelsCoreTest.kt`.
    #[test]
    fn stored_levels_take_precedence_even_without_a_basis() {
        let levels = crate::week_levels::WeekLevels::new(10.0, vec![12.0, 14.0]);
        let intent = PlanIntent {
            levels: Some(levels.clone()),
            ..PlanIntent::NONE
        };
        assert_eq!(
            Some(levels),
            plan_levels_core(
                &intent,
                None,
                3,
                &TrainingMethod::Daniels(DanielsMethod::default()),
                None,
                5,
                1
            )
        );
        assert!(plan_levels_core(
            &PlanIntent::NONE,
            None,
            3,
            &TrainingMethod::Daniels(DanielsMethod::default()),
            None,
            5,
            1
        )
        .is_none());
    }

    #[test]
    fn fallback_derives_levels_for_the_full_weeks() {
        let basis = crate::progression_rule::ProgressionBasis {
            current_volume: Some(20_000.0),
            ..Default::default()
        };
        let method = TrainingMethod::Daniels(DanielsMethod::default());
        let step = progression_rule::per_session_step(method.volume_unit(), None);
        let result = plan_levels_core(
            &PlanIntent::NONE,
            Some(&basis),
            3,
            &method,
            None,
            5,
            1,
        )
        .expect("a basis with current volume derives levels");
        assert_eq!(
            crate::week_levels::WeekLevels::new(
                20_000.0,
                progression_rule::levels(20_000.0, 3, step, 4)
            ),
            result
        );
    }
}