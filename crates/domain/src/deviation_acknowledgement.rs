//! Whether a live accepted deviation acknowledges a finding — DeviationAcknowledgement.kt.

use chrono::NaiveDate;

use crate::accepted_deviation::AcceptedDeviation;
use crate::calendar_math::monday_on_or_before;
use crate::move_labels::MoveLabels;
use crate::plan_intent::PlanIntent;
use crate::rule::Rule;

/// Whether a live accepted deviation acknowledges a finding on the given workout and date.
pub fn acknowledges_deviation(
    live: &[AcceptedDeviation],
    rule: &Rule,
    workout_id: Option<i64>,
    date: Option<NaiveDate>,
    intent: Option<&PlanIntent>,
) -> bool {
    live.iter().any(|d| {
        let answers = match rule {
            Rule::R1 | Rule::R2 | Rule::R3 | Rule::R6 => {
                rule.check_name() == Some(d.label.as_str())
            }
            Rule::R4 => {
                rule.check_name() == Some(d.label.as_str())
                    || d.label == MoveLabels::RACE_TAPER
            }
            Rule::R5 => intent.is_some_and(|i| {
                rule.check_name_for(i).is_some_and(|name| name == d.label)
            }),
            Rule::Away => d.label == MoveLabels::UNAVAILABLE_DAY,
            Rule::Limited => d.label == MoveLabels::LIMITED_DAY,
            _ => false,
        };
        answers
            && if matches!(rule, Rule::R1) {
                date.is_some_and(|date| {
                    monday_on_or_before(date)
                        == d.week_monday.unwrap_or_else(|| monday_on_or_before(d.date))
                })
            } else if let Some(id) = workout_id {
                d.covered().contains(&id)
            } else {
                rule.check_name().is_some()
                    && d.targets.is_empty()
                    && d.week_monday == date.map(monday_on_or_before)
            }
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::plan_intent::PlanIntent;
    use std::collections::BTreeMap;

    fn date(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn acknowledged(
        deviation: AcceptedDeviation,
        rule: &Rule,
        workout_id: Option<i64>,
        day: Option<NaiveDate>,
        plan: Option<&PlanIntent>,
    ) -> bool {
        acknowledges_deviation(&[deviation], rule, workout_id, day, plan)
    }

    /// Mirrors `DeviationAcknowledgementTest.kt`'s `weekly checks acknowledge the whole stored week
    /// only`.
    #[test]
    fn weekly_checks_acknowledge_the_whole_stored_week_only() {
        let intent = PlanIntent {
            taper_weeks: Some(2),
            ..PlanIntent::NONE
        };
        let accepted = AcceptedDeviation {
            workout_id: 1,
            date: date(2026, 12, 1),
            label: Rule::R1
                .check_name()
                .expect("rule 1 names its check")
                .to_string(),
            week_monday: Some(date(2026, 11, 30)),
            reason: "reason".to_string(),
            targets: BTreeMap::new(),
        };
        assert!(acknowledged(
            accepted.clone(),
            &Rule::R1,
            Some(2),
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted.clone(),
            &Rule::R1,
            Some(2),
            Some(date(2026, 12, 7)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted,
            &Rule::R1,
            Some(2),
            None,
            Some(&intent)
        ));
    }

    /// Mirrors `DeviationAcknowledgementTest.kt`'s `workout checks require matching targets and rule
    /// labels`.
    #[test]
    fn workout_checks_require_matching_targets_and_rule_labels() {
        let intent = PlanIntent {
            taper_weeks: Some(2),
            ..PlanIntent::NONE
        };
        let accepted = AcceptedDeviation {
            workout_id: 1,
            date: date(2026, 12, 1),
            label: "Race taper".to_string(),
            week_monday: Some(date(2026, 11, 30)),
            reason: "reason".to_string(),
            targets: BTreeMap::from([(2, date(2026, 12, 1))]),
        };
        assert!(acknowledged(
            accepted.clone(),
            &Rule::R4,
            Some(2),
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted.clone(),
            &Rule::R4,
            Some(1),
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted.clone(),
            &Rule::R3,
            Some(2),
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted,
            &Rule::R4,
            None,
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
    }

    /// Mirrors `DeviationAcknowledgementTest.kt`'s `plan-wide peak checks match the current taper and
    /// week`.
    #[test]
    fn plan_wide_peak_checks_match_the_current_taper_and_week() {
        let intent = PlanIntent {
            taper_weeks: Some(2),
            ..PlanIntent::NONE
        };
        let other = PlanIntent {
            taper_weeks: Some(1),
            ..PlanIntent::NONE
        };
        let accepted = AcceptedDeviation {
            workout_id: 1,
            date: date(2026, 12, 1),
            label: Rule::R5
                .check_name_for(&intent)
                .expect("rule 5 names its check"),
            week_monday: Some(date(2026, 11, 30)),
            reason: "reason".to_string(),
            targets: BTreeMap::new(),
        };
        assert!(acknowledged(
            accepted.clone(),
            &Rule::R5,
            None,
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
        assert!(!acknowledged(
            accepted.clone(),
            &Rule::R5,
            None,
            Some(date(2026, 12, 1)),
            Some(&other)
        ));
        assert!(!acknowledged(
            accepted.clone(),
            &Rule::R5,
            None,
            Some(date(2026, 12, 1)),
            None
        ));
        assert!(!acknowledged(
            AcceptedDeviation {
                targets: BTreeMap::from([(2, date(2026, 12, 1))]),
                ..accepted
            },
            &Rule::R5,
            None,
            Some(date(2026, 12, 1)),
            Some(&intent)
        ));
    }
}
