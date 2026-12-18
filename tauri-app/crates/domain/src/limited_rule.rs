//! The Limited card — rules/LimitedRule.kt.

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availabilities;
use crate::availability::Availability;
use crate::classified_workout::ClassifiedWorkout;
use crate::decimal_format::kotlin_double_to_string;
use crate::hard_days::WorkoutKind;
use crate::progression_rule;
use crate::rule::ProposedChange;
use crate::rule_draft::{easy_leaf_at_pace, own_easy_pace, shortened, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::time_format::format_minutes;
use crate::volume_format::format_volume;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_model::{StepNode, Zone};

const CITATION: &str = "App default (no book source): a limited day holds easy running only, within its time cap at the slow edge of the E band";

/// The Limited card (SPEC AC 80–83, 233): on a limited day, resolved from the athlete's away periods
/// and LIMITED calendar spans only (never a limited weekday of the run pattern), a long run or session
/// from today becomes one easy step at the least of its own volume, the day's cap and the largest other
/// easy run of its week, and an easy run over the cap is shortened to it. Each is an ordinary workout
/// edit (AC 82). The race is exempt (AC 208).
pub struct LimitedRule;

impl LimitedRule {
    pub fn drafts(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let spans: Vec<_> = input
            .calendar_spans
            .iter()
            .filter(|it| it.restricts())
            .cloned()
            .collect();
        if spans.is_empty() {
            return Vec::new();
        }
        plan.workouts
            .iter()
            .filter(|it| {
                it.date >= input.today && it.kind != WorkoutKind::Race && it.workout.doc.is_some()
            })
            .filter_map(|workout| {
                let day = availabilities::resolve(&spans, workout.date);
                if day.availability != Availability::Limited {
                    return None;
                }
                // A cap converts to volume at the slow edge of the plan's E band (AC 51); without one
                // it caps nothing.
                let cap = day.cap_sec.and_then(|sec| {
                    plan.paces.get(&Zone::E).map(|e| {
                        let unit = plan.method.volume_unit();
                        progression_rule::cap_volume(
                            sec,
                            unit,
                            e.slow_sec_per_mi,
                            plan.distance_unit,
                        ) as f64
                            * progression_rule::rounding_unit(unit, plan.distance_unit)
                    })
                });
                let limit = day
                    .cap_sec
                    .map(|sec| format!(" (at most {})", format_minutes(sec as f64)))
                    .unwrap_or_default();
                if workout.kind == WorkoutKind::Easy {
                    Self::shortened_to_cap(plan, workout, cap, &limit)
                } else {
                    Some(Self::eased(plan, workout, cap, &limit))
                }
            })
            .collect()
    }

    /// `workout`, a long run or session, as one easy step at the least of its volume, `cap` and its
    /// week's largest other easy run.
    fn eased(
        plan: &AnalysedPlan,
        workout: &ClassifiedWorkout,
        cap: Option<f64>,
        limit: &str,
    ) -> RuleDraft {
        // Kotlin's `it !== workout` is identity; the workout ids are unique within a plan.
        let largest_easy = plan
            .week(workout.week_index)
            .iter()
            .filter(|it| it.workout.id != workout.workout.id && it.kind == WorkoutKind::Easy)
            // Kotlin's `maxOfOrNull` keeps the first maximum, so a strict `>` fold replaces it.
            .fold(None, |best: Option<f64>, it| match best {
                None => Some(it.volume),
                Some(b) if it.volume > b => Some(it.volume),
                _ => best,
            });
        let volume = [Some(workout.volume), cap, largest_easy]
            .into_iter()
            .flatten()
            .fold(f64::INFINITY, f64::min);
        let kind = if workout.kind == WorkoutKind::Long {
            "long run"
        } else {
            "session"
        };
        Self::draft(
            workout,
            vec![StepNode::Leaf(easy_leaf_at_pace(
                plan,
                volume,
                own_easy_pace(plan, workout),
            ))],
            &format!(
                "A limited day{limit} holds easy running only: this {kind} becomes an easy run of {}.",
                format_volume(&plan.method, volume, plan.distance_unit),
            ),
            cap,
            // Kotlin's `change: ProposedChange? = null` default.
            None,
        )
    }

    /// `workout`, an easy run, shortened to `cap`; null without a cap or when it is within it.
    fn shortened_to_cap(
        plan: &AnalysedPlan,
        workout: &ClassifiedWorkout,
        cap: Option<f64>,
        limit: &str,
    ) -> Option<RuleDraft> {
        let cap = cap?;
        if workout.volume <= cap + VOLUME_EPSILON {
            return None;
        }
        let steps = shortened(
            plan,
            workout,
            &workout.workout.doc.as_ref()?.steps,
            workout.volume - cap,
        )?;
        Some(Self::draft(
            workout,
            steps,
            &format!(
                "A limited day{limit}: this easy run is shortened to {}.",
                format_volume(&plan.method, cap, plan.distance_unit),
            ),
            Some(cap),
            Some(ProposedChange::Shorten),
        ))
    }

    fn draft(
        workout: &ClassifiedWorkout,
        steps: Vec<StepNode>,
        reason: &str,
        cap: Option<f64>,
        change: Option<ProposedChange>,
    ) -> RuleDraft {
        RuleDraft {
            change,
            ..RuleDraft::new(
                RuleIds::LIMITED,
                reason,
                CITATION,
                Some(workout.clone()),
                Some(steps),
                None,
                None,
                None,
                // Kotlin's `cap?.toString()` is the JVM `Double.toString`; the repo's
                // `kotlin_double_to_string` reproduces it.
                vec![cap.map(kotlin_double_to_string).unwrap_or_default()],
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar_span::CalendarSpan;
    use crate::constants::METERS_PER_MILE;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::revisable::Revisable;
    use crate::span_kind::SpanKind;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_classifier;
    use crate::workout_model::{step_labels, DistanceUnit, LeafStep, StepIntensity, WorkoutDoc};
    use chrono::NaiveDate;
    use std::collections::{BTreeMap, BTreeSet};

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn workout(id: i64, day: i32, label: &str, miles: f64) -> PlanWorkout {
        PlanWorkout {
            id,
            folder_id: 10,
            day,
            name: label.to_string(),
            description: None,
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some(label),
                    None,
                    Some(miles * METERS_PER_MILE),
                    Some(DistanceUnit::MI),
                    None,
                    StepIntensity::Active,
                ))],
            }),
        }
    }

    /// Mirrors `LimitedRuleCommonTest.kt`'s `a limited long run becomes no longer than the largest
    /// easy run and past runs are ignored`, up to the `RulesEngine.analyse` assertions, which move
    /// with the rules-engine batch.
    #[test]
    fn a_limited_long_run_becomes_no_longer_than_the_largest_easy_run_and_past_runs_are_ignored() {
        let today = d(2027, 3, 1);
        let workouts = vec![
            workout(1, 0, step_labels::EASY, 4.0),
            workout(2, 1, step_labels::LONG, 8.0),
        ];
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(today),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let method = TrainingMethod::Daniels(DanielsMethod::default());
        let paces = workout_classifier::labelled_paces(&workouts);
        let plan = workout_classifier::classify(
            &folder,
            &workouts,
            &method,
            None,
            &paces,
            None,
            false,
            DistanceUnit::MI,
            false,
        );
        let limited = CalendarSpan::new(
            -1,
            SpanKind::Away,
            today,
            d(2027, 3, 2),
            "",
            None,
            Availability::Limited,
        );
        let input = AnalysisInput {
            today,
            plan: Some(plan),
            method_known: true,
            runs_per_week: 2,
            volume_ceiling: None,
            activities: vec![],
            activities_from: today,
            wellness: vec![],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans: vec![limited],
            athlete_basis: Default::default(),
            plan_basis: None,
            goal_time_sec: None,
            goal_before_layoff: None,
            anchor: None,
            anchor_projected: false,
            anchor_name: None,
            realign_anchor: None,
            realign_anchor_projected: false,
            threshold_settings_id: None,
            threshold_anchor_folder_id: None,
            plan_intent: PlanIntent::NONE,
            revisable: Revisable::Yes,
            realign_input: None,
            accepted_deviations: vec![],
            down_weeks_exempt: true,
            fixed_workout_ids: BTreeSet::new(),
            judged_weeks: None,
            plan_week_limits: BTreeMap::new(),
            chains_per_run: false,
            race_days: BTreeMap::new(),
        };
        let drafts = LimitedRule::drafts(&input);
        assert_eq!(1, drafts.len(), "one limited draft");
        let draft = &drafts[0];
        let target = draft.target.as_ref().expect("a targeted draft");
        assert_eq!(2, target.workout.id);
        let steps = draft
            .after_steps
            .as_ref()
            .expect("an edit states its steps");
        assert_eq!(1, steps.len(), "one easy step");
        let StepNode::Leaf(leaf) = &steps[0] else {
            panic!("expected a leaf step");
        };
        assert_eq!(
            4.0 * METERS_PER_MILE,
            leaf.distance_m.expect("a distance step")
        );
        let later = AnalysisInput {
            today: d(2027, 3, 3),
            ..input.clone()
        };
        assert!(LimitedRule::drafts(&later).is_empty());
    }
}
