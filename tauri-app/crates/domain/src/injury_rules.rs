//! §6 rule 8 (symptoms override everything), its wellness confirm prompt, and rule 7 (hill sprints)
//! — rules/InjuryRules.kt.

use std::collections::HashMap;

use chrono::{Datelike, Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::classified_workout::ClassifiedWorkout;
use crate::date_format::format_short_date;
use crate::decimal_format::format_decimal;
use crate::hard_days::WorkoutKind;
use crate::injury_report::{CompletedWorkout, InjuryReport, INJURY_NIGGLE_THRESHOLD};
use crate::rule::ProposedChange;
use crate::rule_draft::RuleDraft;
use crate::rule_draft::{
    easy_of_equal_duration, easy_volume, running_volume, shortened, WrittenAmount,
};
use crate::rule_ids::RuleIds;
use crate::volume_format::format_volume;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_classifier;
use crate::workout_model::{LeafStep, RepeatBlock, StepNode, Zone};

// intervals.icu's wellness field for the 1–4 injury score.
const INJURY_FIELD: &str = "injury";

// A report covers its start day and the six after it.
const REPORT_WINDOW_DAYS: i64 = 6;

// How recent a wellness injury score must be to prompt a report.
const CONFIRM_WINDOW_DAYS: i64 = 3;

// How far back a completed hill-sprint workout can explain a next-morning niggle.
const HILL_LOOKBACK_DAYS: i64 = 14;

const DAY_ORDINALS: [&str; 31] = [
    "first",
    "second",
    "third",
    "fourth",
    "fifth",
    "sixth",
    "seventh",
    "eighth",
    "ninth",
    "tenth",
    "eleventh",
    "twelfth",
    "thirteenth",
    "fourteenth",
    "fifteenth",
    "sixteenth",
    "seventeenth",
    "eighteenth",
    "nineteenth",
    "twentieth",
    "twenty first",
    "twenty second",
    "twenty third",
    "twenty fourth",
    "twenty fifth",
    "twenty sixth",
    "twenty seventh",
    "twenty eighth",
    "twenty ninth",
    "thirtieth",
    "thirty first",
];

// The marker step takes at most this share of the step it is split from.
const MAX_MARKER_SHARE: f64 = 0.5;

// Ends a rule 8 reason driven by a calendar span rather than an in-app report.
const CALENDAR_SOURCE: &str = " (from your intervals.icu calendar)";

const SYMPTOMS_CITATION: &str = "Copeland, The Norwegian Singles Method ch. 7 (train around a niggle, never through it); \
Hudson & Fitzgerald, Run Faster from the 5K to the Marathon (hill sprints are the first thing to drop)";
const HILLS_CITATION: &str = "Hudson & Fitzgerald, Run Faster from the 5K to the Marathon (hill sprints for injury-prone runners); \
Copeland, The Norwegian Singles Method ch. 7 (back off when a niggle appears)";

/// Rule 8, its confirm prompt, and rule 7.
pub struct InjuryRules;

impl InjuryRules {
    /// Rule 8 for `report`: in its week (from today at the earliest) each quality session becomes easy
    /// running of equal duration (AC 32) and hill sprints go while strides stay (AC 34); the first long
    /// run from then on loses the method's injury cut (AC 33). One draft per changed workout, all in
    /// one group.
    pub fn rule8(input: &AnalysisInput, report: &InjuryReport) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let report_start = report.start_date;
        let from = input.today.max(report_start);
        let to = report_start + Duration::days(REPORT_WINDOW_DAYS);
        // An accepted cut leaves a step marked with this report's start in the plan, so the report
        // never cuts a long run twice, even when the cut run stops being the week's long run and
        // another one takes its place.
        let marker = Self::cut_label(report);
        let already_cut = plan.workouts.iter().any(|w| {
            w.date >= report_start
                && w.workout
                    .doc
                    .as_ref()
                    .map(|doc| doc.leaves())
                    .unwrap_or_default()
                    .iter()
                    .any(|leaf| leaf.has_label(&marker))
        });
        let first_long = plan
            .workouts
            .iter()
            .filter(|w| !already_cut && w.kind == WorkoutKind::Long && w.date >= from)
            // Kotlin's `minWithOrNull(compareBy(date, id))` keeps the first minimum; so does
            // `min_by_key`, and the ids are unique within a plan anyway.
            .min_by_key(|w| (w.date, w.workout.id));
        let long_cut = plan.method.injury_long_run_cut();
        let is_first_long =
            |w: &ClassifiedWorkout| first_long.is_some_and(|fl| fl.workout.id == w.workout.id);
        plan.workouts
            .iter()
            .flat_map(|workout| {
                // An unread long run cannot be edited, but it still owes the cut: say so rather than
                // skip it.
                let mut steps = match workout.workout.doc.as_ref() {
                    Some(doc) => doc.steps.clone(),
                    None => {
                        return if is_first_long(workout) {
                            vec![Self::long_cut_advisory(plan, report, workout, long_cut)]
                        } else {
                            Vec::new()
                        };
                    }
                };
                let mut actions: Vec<String> = Vec::new();
                // The title names the change: easy running for a session, else the cut, else dropped
                // hills.
                let mut change: Option<ProposedChange> = None;
                let in_window = workout.date >= from && workout.date <= to;
                if in_window && workout.kind == WorkoutKind::Quality {
                    steps = vec![StepNode::Leaf(easy_of_equal_duration(plan, workout))];
                    actions.push(
                        "the quality session becomes easy running of the same duration".to_string(),
                    );
                    change = Some(ProposedChange::RunEasy);
                } else if in_window && workout.has_hill_sprints {
                    steps = Self::without_hills(&steps);
                    actions.push("hill sprints are dropped, strides kept".to_string());
                    change = Some(ProposedChange::DropHills);
                }
                let mut cut_advisory: Option<RuleDraft> = None;
                if is_first_long(workout) {
                    // The method's cut, never taking the run below the shortest easy run.
                    let cut = long_cut.min(workout.volume - plan.method.easy_run_minimum());
                    // Only top-level easy running shrinks, and some of it must stay to carry the
                    // marker; a partial cut would mark the report as handled, so a run that cannot
                    // lose the whole cut gets an advisory instead.
                    let cut_steps = if cut > 0.0 && cut < easy_volume(plan, &steps) - VOLUME_EPSILON
                    {
                        shortened(plan, workout, &steps, cut)
                    } else {
                        None
                    };
                    if let Some(cut_steps) = cut_steps {
                        steps = Self::with_cut_marker(plan, &cut_steps, &marker);
                        actions.push(format!(
                            "the long run is cut by {} to {}",
                            format_volume(&plan.method, cut, plan.distance_unit),
                            format_volume(
                                &plan.method,
                                running_volume(plan, workout, &steps),
                                plan.distance_unit,
                            ),
                        ));
                        change = Some(ProposedChange::Shorten);
                    } else if cut > 0.0 {
                        cut_advisory = Some(Self::long_cut_advisory(plan, report, workout, cut));
                    }
                }
                if actions.is_empty() {
                    return cut_advisory.into_iter().collect();
                }
                let mut result: Vec<RuleDraft> = cut_advisory.into_iter().collect();
                result.push(RuleDraft {
                    change,
                    ..RuleDraft::new(
                        &RuleIds::rule(8),
                        &Self::sourced(
                            report,
                            &format!(
                                "Injury reported from {}: {}. Do not train through symptoms.",
                                format_short_date(report.start_date),
                                actions.join("; "),
                            ),
                        ),
                        SYMPTOMS_CITATION,
                        Some(workout.clone()),
                        Some(steps),
                        None,
                        None,
                        Some(&report.start_date.to_string()),
                        vec![
                            report.start_date.to_string(),
                            format_volume(&plan.method, long_cut, plan.distance_unit),
                        ],
                    )
                });
                result
            })
            .collect()
    }

    /// Rule 8's long-run cut as advice, for a long run whose top-level easy running cannot lose `cut`
    /// or whose steps could not be read (AC 33).
    fn long_cut_advisory(
        plan: &AnalysedPlan,
        report: &InjuryReport,
        long: &ClassifiedWorkout,
        cut: f64,
    ) -> RuleDraft {
        let method = &plan.method;
        let readable = long.workout.doc.is_some();
        let why = if readable {
            "too little of it is plain easy running to cut here"
        } else {
            "its steps could not be read"
        };
        let current = if readable {
            format!(
                "long run {} on {}",
                format_volume(method, long.volume, plan.distance_unit),
                format_short_date(long.date),
            )
        } else {
            format!(
                "long run on {}, steps not read",
                format_short_date(long.date),
            )
        };
        let proposed = if readable {
            format!(
                "long run at most {}",
                format_volume(method, long.volume - cut, plan.distance_unit),
            )
        } else {
            format!(
                "long run {} shorter",
                format_volume(method, cut, plan.distance_unit),
            )
        };
        RuleDraft::new(
            &RuleIds::rule(8),
            &Self::sourced(
                report,
                &format!(
                    "Injury reported from {}: the long run on {} should be {} shorter, but {why}: \
                     shorten it by hand, repeats included. Do not train through symptoms.",
                    format_short_date(report.start_date),
                    format_short_date(long.date),
                    format_volume(method, cut, plan.distance_unit),
                ),
            ),
            SYMPTOMS_CITATION,
            None,
            None,
            Some(current.as_str()),
            Some(proposed.as_str()),
            Some(&report.start_date.to_string()),
            vec![
                report.start_date.to_string(),
                long.workout.id.to_string(),
                format_volume(method, long.volume, plan.distance_unit),
                format_volume(method, cut, plan.distance_unit),
            ],
        )
    }

    /// `reason`, naming the calendar as its source when `report` is a calendar span (AC 32).
    fn sourced(report: &InjuryReport, reason: &str) -> String {
        if report.from_calendar {
            format!("{reason}{CALENDAR_SOURCE}")
        } else {
            reason.to_string()
        }
    }

    /// One advisory when the latest wellness injury score is from the last three days and at least
    /// [`INJURY_NIGGLE_THRESHOLD`], prompting an injury report (AC 35-37).
    pub fn confirm(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(latest) = input
            .wellness
            .iter()
            .filter(|r| r.date <= input.today && r.values.contains_key(INJURY_FIELD))
            // Kotlin's `maxByOrNull` keeps the first maximum, so a strict `>` fold replaces it.
            .fold(
                None,
                |best: Option<&crate::wellness::WellnessRecord>, r| match best {
                    None => Some(r),
                    Some(b) if r.date > b.date => Some(r),
                    _ => best,
                },
            )
        else {
            return Vec::new();
        };
        let score = latest
            .values
            .get(INJURY_FIELD)
            .copied()
            .expect("the filter keeps only records with an injury score");
        let latest_date = latest.date;
        if latest_date < input.today - Duration::days(CONFIRM_WINDOW_DAYS)
            || score < INJURY_NIGGLE_THRESHOLD
        {
            return Vec::new();
        }
        vec![RuleDraft::new(
            RuleIds::INJURY_CONFIRM,
            &format!(
                "Wellness on {} scores injury {}. If something hurts, report it so the plan cuts to easy running until it settles.",
                format_short_date(latest_date),
                format_decimal(score).expect("a finite score"),
            ),
            SYMPTOMS_CITATION,
            None,
            None,
            Some(&format!(
                "injury {} on {}, no injury reported",
                format_decimal(score).expect("a finite score"),
                format_short_date(latest_date),
            )),
            Some("report the injury"),
            None,
            vec![
                latest.date.to_string(),
                format_decimal(score).expect("a finite score"),
            ],
        )]
    }

    /// Rule 7: when the morning after a hill-sprint workout completed in the last two weeks scores
    /// injury at least [`INJURY_NIGGLE_THRESHOLD`], every workout from today with hill sprints drops
    /// them and keeps its strides (AC 60).
    pub fn rule7(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let by_id: HashMap<i64, &ClassifiedWorkout> =
            plan.workouts.iter().map(|w| (w.workout.id, w)).collect();
        let injury_by_date: HashMap<NaiveDate, f64> = input
            .wellness
            .iter()
            .filter_map(|r| r.values.get(INJURY_FIELD).map(|score| (r.date, *score)))
            .collect();
        let trigger = input
            .completed_workouts
            .iter()
            .filter(|c| {
                c.date >= input.today - Duration::days(HILL_LOOKBACK_DAYS) && c.date <= input.today
            })
            .filter(|c| by_id.get(&c.workout_id).is_some_and(|w| w.has_hill_sprints))
            .filter(|c| {
                (injury_by_date
                    .get(&(c.date + Duration::days(1)))
                    .copied()
                    .unwrap_or(0.0))
                    >= INJURY_NIGGLE_THRESHOLD
            })
            // Kotlin's `maxWithOrNull(compareBy(date, workoutId))` keeps the first maximum.
            .fold(None, |best: Option<&CompletedWorkout>, c| match best {
                None => Some(c),
                Some(b) if (c.date, c.workout_id) > (b.date, b.workout_id) => Some(c),
                _ => best,
            });
        let Some(trigger) = trigger else {
            return Vec::new();
        };
        let score = format_decimal(
            injury_by_date
                .get(&(trigger.date + Duration::days(1)))
                .copied()
                .expect("the filter keeps only triggers with a next-morning score"),
        )
        .expect("a finite score");
        plan.workouts
            .iter()
            .filter(|w| w.date >= input.today && w.has_hill_sprints)
            .filter_map(|workout| {
                let steps = workout.workout.doc.as_ref()?.steps.clone();
                Some(RuleDraft::new(
                    &RuleIds::rule(7),
                    &format!(
                        "Injury scored {score} the morning after hill sprints on {}: drop the hill sprints and keep the strides.",
                        format_short_date(trigger.date),
                    ),
                    HILLS_CITATION,
                    Some(workout.clone()),
                    Some(Self::without_hills(&steps)),
                    None,
                    None,
                    Some(&trigger.date.to_string()),
                    vec![
                        trigger.date.to_string(),
                        trigger.workout_id.to_string(),
                        score.clone(),
                    ],
                ))
            })
            .collect()
    }

    /// `steps` with the end of their last easy step split off under `label` (at most the method's
    /// shortest easy run, at most half the step), both parts at amounts the encoder writes as they
    /// are. Volume, pace, title and kind stay; only the label marks the cut as applied.
    fn with_cut_marker(plan: &AnalysedPlan, steps: &[StepNode], label: &str) -> Vec<StepNode> {
        let Some(i) = steps.iter().rposition(|node| {
            matches!(node, StepNode::Leaf(leaf) if workout_classifier::leaf_zone(leaf) == Zone::E)
        }) else {
            return steps.to_vec();
        };
        let StepNode::Leaf(leaf) = &steps[i] else {
            return steps.to_vec();
        };
        let amount = WrittenAmount::of(plan, leaf);
        let split = match amount {
            None => vec![StepNode::Leaf(LeafStep {
                label: Some(label.to_string()),
                ..leaf.clone()
            })],
            Some(amount) => {
                let share = MAX_MARKER_SHARE.min(plan.method.easy_run_minimum() / amount.volume());
                let marker = amount.nearest(amount.own * share);
                vec![
                    StepNode::Leaf(amount.with_own(amount.own - marker)),
                    StepNode::Leaf(LeafStep {
                        label: Some(label.to_string()),
                        ..amount.with_own(marker)
                    }),
                ]
            }
        };
        let mut out = steps[..i].to_vec();
        out.extend(split);
        out.extend(steps[i + 1..].to_vec());
        out
    }

    /// The marker label for `report`'s long-run cut: `injury cut march first` for a report from
    /// 1 March.
    fn cut_label(report: &InjuryReport) -> String {
        // Kotlin's `month.name.lowercase()`; chrono's `month()` is a u32, so name it here.
        const MONTH_NAMES: [&str; 12] = [
            "january",
            "february",
            "march",
            "april",
            "may",
            "june",
            "july",
            "august",
            "september",
            "october",
            "november",
            "december",
        ];
        let month = MONTH_NAMES[(report.start_date.month0()) as usize];
        format!(
            "{} {} {}",
            workout_classifier::INJURY_CUT_LABEL,
            month,
            DAY_ORDINALS[(report.start_date.day() - 1) as usize],
        )
    }

    /// `steps` without hill steps, and without repeat blocks left holding only recovery; stride
    /// steps stay.
    fn without_hills(steps: &[StepNode]) -> Vec<StepNode> {
        let is_hill = |leaf: &LeafStep| workout_classifier::leaf_zone(leaf) == Zone::Hill;
        steps
            .iter()
            .filter_map(|node| match node {
                StepNode::Leaf(leaf) if !is_hill(leaf) => Some(node.clone()),
                StepNode::Leaf(_) => None,
                StepNode::Repeat(block) => {
                    let kept: Vec<LeafStep> = block
                        .steps
                        .iter()
                        .filter(|leaf| !is_hill(leaf))
                        .cloned()
                        .collect();
                    if kept.len() == block.steps.len() {
                        Some(node.clone())
                    } else if kept
                        .iter()
                        .all(|leaf| workout_classifier::leaf_zone(leaf) == Zone::Rest)
                    {
                        None
                    } else {
                        Some(StepNode::Repeat(RepeatBlock {
                            reps: block.reps,
                            steps: kept,
                        }))
                    }
                }
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::plan_intent::PlanIntent;
    use crate::revisable::Revisable;
    use crate::wellness::WellnessRecord;
    use chrono::NaiveDate;
    use std::collections::{BTreeMap, BTreeSet, HashMap};

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `InjuryRulesCommonTest.kt`'s `wellness confirmation respects the inclusive
    /// three-day window across leap day`.
    #[test]
    fn wellness_confirmation_respects_the_inclusive_three_day_window_across_leap_day() {
        let today = d(2028, 3, 2);
        let input = AnalysisInput {
            today,
            plan: None,
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: None,
            activities: vec![],
            activities_from: d(2028, 2, 1),
            wellness: vec![WellnessRecord {
                date: d(2028, 2, 28),
                values: HashMap::from([(INJURY_FIELD.to_string(), 2.0)]),
            }],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans: vec![],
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
        // Kotlin's `.single()`.
        let card = InjuryRules::confirm(&input)
            .into_iter()
            .next()
            .expect("one confirm card");
        assert_eq!(
            "injury 2 on Mon 28 Feb, no injury reported",
            card.current_value
                .as_deref()
                .expect("an advisory states its current value")
        );
        let next_day = AnalysisInput {
            today: d(2028, 3, 3),
            ..input.clone()
        };
        assert!(InjuryRules::confirm(&next_day).is_empty());
        let lower = WellnessRecord {
            date: d(2028, 3, 1),
            values: HashMap::from([(INJURY_FIELD.to_string(), 1.0)]),
        };
        let mut wellness = input.wellness.clone();
        wellness.push(lower);
        let lowered = AnalysisInput {
            wellness,
            ..input.clone()
        };
        assert!(InjuryRules::confirm(&lowered).is_empty());
    }
}
