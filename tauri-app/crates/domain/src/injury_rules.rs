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
    use crate::availability::Availability;
    use crate::calendar_span::{CalendarSpan, InjuryCalendarReport};
    use crate::constants::METERS_PER_MILE;
    use crate::num;
    use crate::num::KotlinSum;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::revisable::Revisable;
    use crate::rule_fixtures;
    use crate::rules_engine;
    use crate::span_kind::SpanKind;
    use crate::suggestion::Suggestion;
    use crate::title_deriver;
    use crate::wellness::WellnessRecord;
    use crate::workout_model::{step_labels, DistanceUnit, StepIntensity, WorkoutDoc};
    use chrono::Duration;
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

    // The InjuryRulesTest mirror. `report`, `hill_sprints`, `strides`, `over_ceiling`, `of_rule`,
    // `zones` and `accept` are the Kotlin test class's private members; `single`, `single_by` and
    // `single_leaf` are Kotlin's `single()` / `single { … }` assertions.

    /// The Kotlin `report`: an injury report starting on [`rule_fixtures::start`].
    fn report() -> InjuryReport {
        InjuryReport::new(rule_fixtures::start(), "sore foot", None)
    }

    /// The Kotlin `hillSprints`: 6 × (8 s hill sprints at the R band + 90 s walk back at rest).
    fn hill_sprints() -> RepeatBlock {
        RepeatBlock {
            reps: 6,
            steps: vec![
                LeafStep::new(
                    Some(step_labels::HILL_SPRINTS),
                    Some(8),
                    None,
                    None,
                    rule_fixtures::d_bands().r,
                    StepIntensity::Active,
                ),
                LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(90),
                    None,
                    None,
                    Some(rule_fixtures::d_bands().rest),
                    StepIntensity::Rest,
                ),
            ],
        }
    }

    /// The Kotlin `strides`: 6 × (20 s strides at the R band + 60 s walk back at rest).
    fn strides() -> RepeatBlock {
        RepeatBlock {
            reps: 6,
            steps: vec![
                LeafStep::new(
                    Some(step_labels::STRIDES),
                    Some(20),
                    None,
                    None,
                    rule_fixtures::d_bands().r,
                    StepIntensity::Active,
                ),
                LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(60),
                    None,
                    None,
                    Some(rule_fixtures::d_bands().rest),
                    StepIntensity::Rest,
                ),
            ],
        }
    }

    /// The Kotlin `overCeiling`: three easy 5 mi runs, a T session on day 1 and an 8 mi long run:
    /// well over a 20 mi ceiling.
    fn over_ceiling() -> AnalysedPlan {
        let workouts = [
            rule_fixtures::workout(
                1,
                0,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                1,
                rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                2,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 3",
            ),
            rule_fixtures::workout(
                4,
                4,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 4",
            ),
            rule_fixtures::workout(
                5,
                6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                "Run 5",
            ),
        ];
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// The Kotlin `List<Suggestion>.ofRule`; [id] takes a rule id string or a derived
    /// `RuleIds::rule(n)`.
    fn of_rule(suggestions: &[Suggestion], id: impl AsRef<str>) -> Vec<Suggestion> {
        suggestions
            .iter()
            .filter(|s| s.rule_id == id.as_ref())
            .cloned()
            .collect()
    }

    /// The Kotlin `zones`: each proposed leaf's zone.
    fn zones(s: &Suggestion) -> Vec<Zone> {
        rule_fixtures::after_leaves(s)
            .iter()
            .map(workout_classifier::leaf_zone)
            .collect()
    }

    /// The Kotlin `accept`: [workouts] after accepting [s]; its target takes the proposed steps and
    /// title, as Accept writes them.
    fn accept(workouts: &[PlanWorkout], s: &Suggestion) -> Vec<PlanWorkout> {
        let after = s.after.as_ref().expect("an accepted change has an after");
        let target = s.target_workout_id.expect("a targeted change has a target");
        workouts
            .iter()
            .map(|w| {
                if w.id == target {
                    PlanWorkout {
                        name: after.name.clone(),
                        description: Some(after.text.clone()),
                        doc: Some(WorkoutDoc {
                            steps: after.steps.clone().expect("an edit carries steps"),
                        }),
                        ..w.clone()
                    }
                } else {
                    w.clone()
                }
            })
            .collect()
    }

    /// Kotlin's `List<Suggestion>.single()`.
    fn single(suggestions: &[Suggestion]) -> Suggestion {
        assert_eq!(1, suggestions.len(), "expected exactly one suggestion");
        suggestions[0].clone()
    }

    /// Kotlin's `List<Suggestion>.single { pred }`.
    fn single_by(suggestions: &[Suggestion], pred: impl Fn(&Suggestion) -> bool) -> Suggestion {
        let matches: Vec<Suggestion> = suggestions.iter().filter(|s| pred(s)).cloned().collect();
        assert_eq!(1, matches.len(), "expected exactly one matching suggestion");
        matches.into_iter().next().expect("one match")
    }

    /// Kotlin's `List<LeafStep>.single()`.
    fn single_leaf(leaves: &[LeafStep]) -> LeafStep {
        assert_eq!(1, leaves.len(), "expected exactly one leaf");
        leaves[0].clone()
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 turns each quality session in the report week into one
    /// easy step of equal planned duration (AC 32)`.
    #[test]
    fn rule_8_turns_each_quality_session_in_the_report_week_into_one_easy_step_of_equal_planned_duration(
    ) {
        let daniels = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    8,
                    rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(daniels.clone()), rule_fixtures::start())
        });
        let easy = single_leaf(&rule_fixtures::after_leaves(&single_by(&result, |s| {
            s.target_workout_id == Some(1)
        })));

        assert_eq!(Some(step_labels::EASY.to_string()), easy.label);
        assert_eq!(Some(rule_fixtures::d_bands().e), easy.pace);
        assert_eq!(StepIntensity::Active, easy.intensity);
        let planned: f64 = daniels
            .workouts
            .iter()
            .find(|w| w.workout.id == 1)
            .expect("workout 1")
            .zone_time_sec
            .values()
            .kotlin_sum();
        let computed = easy.distance_m.expect("an easy run carries a distance") / METERS_PER_MILE
            * rule_fixtures::d_bands().e.mid_sec_per_mi();
        assert!((planned - computed).abs() < 1e-6);
        assert!(result.iter().all(|s| s.target_workout_id != Some(2)));

        let singles = rule_fixtures::plan(
            &[
                rule_fixtures::workout(1, 1, rule_fixtures::singles_session(4, 8), "Run 1"),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        90,
                        step_labels::LONG,
                    ))],
                    "Run 3",
                ),
            ],
            rule_fixtures::singles(),
            None,
        );
        let singles_result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(singles.clone()), rule_fixtures::start())
        });
        let singles_easy = single_leaf(&rule_fixtures::after_leaves(
            singles_result.first().expect("a card"),
        ));
        let planned_sec = num::kotlin_round(
            singles
                .workouts
                .first()
                .expect("first workout")
                .zone_time_sec
                .values()
                .kotlin_sum(),
        ) as i32;
        assert_eq!(
            planned_sec,
            singles_easy
                .duration_sec
                .expect("a time step carries a duration")
        );
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 covers quality sessions from today through report
    /// start + 6 days only (AC 32)`.
    #[test]
    fn rule_8_covers_quality_sessions_from_today_through_report_start_plus_6_days_only() {
        let workouts = [
            rule_fixtures::workout(
                1,
                3,
                rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                5,
                rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                8,
                rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                "Run 3",
            ),
            rule_fixtures::workout(
                4,
                9,
                rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                "Run 4",
            ),
        ];
        // Reported on day 2, so the window runs to day 8; today is day 4, so day 3 has passed and
        // day 9 is outside.
        let late = InjuryReport::new(
            rule_fixtures::start() + Duration::days(2),
            "sore calf",
            None,
        );
        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![late],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &workouts,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start() + Duration::days(4),
            )
        });
        let ids: Vec<Option<i64>> = result.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2), Some(3)], ids);
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 cuts the first long run from the report on by the
    /// method's injury cut, 2 mi or 20 min (AC 33)`.
    #[test]
    fn rule_8_cuts_the_first_long_run_from_the_report_on_by_the_method_s_injury_cut_2_mi_or_20_min()
    {
        assert!(
            (rule_fixtures::mi(2.0) - rule_fixtures::danjels().injury_long_run_cut()).abs() < 1e-9
        );
        assert!((20.0 * 60.0 - rule_fixtures::singles().injury_long_run_cut()).abs() < 1e-9);

        let workouts = [
            rule_fixtures::workout(
                1,
                13,
                vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                20,
                vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                "Run 2",
            ),
        ];
        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &workouts,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start(),
            )
        });
        let ids: Vec<Option<i64>> = result.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(1)], ids);
        let remaining: f64 = rule_fixtures::after_leaves(&single(&result))
            .iter()
            .map(|leaf| leaf.distance_m.expect("a distance step"))
            .kotlin_sum();
        assert!(
            (rule_fixtures::mi(8.0) - rule_fixtures::danjels().injury_long_run_cut() - remaining)
                .abs()
                < 1e-6
        );

        let singles = rule_fixtures::plan(
            &[rule_fixtures::workout(
                1,
                6,
                vec![StepNode::Leaf(rule_fixtures::easy_min(
                    90,
                    step_labels::LONG,
                ))],
                "Run 1",
            )],
            rule_fixtures::singles(),
            None,
        );
        let cut = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(singles), rule_fixtures::start())
        }));
        let remaining_sec: i32 = rule_fixtures::after_leaves(&cut)
            .iter()
            .map(|leaf| leaf.duration_sec.expect("a time step"))
            .sum();
        assert_eq!(
            90 * 60 - rule_fixtures::singles().injury_long_run_cut() as i32,
            remaining_sec
        );
    }

    /// Mirrors `InjuryRulesTest.kt`'s `an accepted rule 8 long run cut keeps its derived title and is
    /// not cut again on reanalysis (AC 33)`.
    #[test]
    fn an_accepted_rule_8_long_run_cut_keeps_its_derived_title_and_is_not_cut_again_on_reanalysis()
    {
        let workouts = [
            rule_fixtures::workout(
                1,
                6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                13,
                vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                "Run 2",
            ),
        ];
        let cut = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &workouts,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start(),
            )
        }));
        let after = cut.after.as_ref().expect("an accepted change has an after");
        let accepted =
            rule_fixtures::plan(&accept(&workouts, &cut), rule_fixtures::danjels(), None);

        // The verifier compares a live title with the one its steps derive, so the title carries no marker.
        let derived = title_deriver::derive(
            &WorkoutDoc {
                steps: after.steps.clone().expect("an edit carries steps"),
            },
            None,
            rule_fixtures::danjels().title_style(),
            DistanceUnit::MI,
        )
        .expect("a derivable title");
        assert_eq!(derived, after.name);
        assert!(after.name.starts_with("Long Run"), "{}", after.name);
        assert_eq!(
            WorkoutKind::Long,
            accepted.workouts.first().expect("a workout").kind
        );
        assert!(rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(accepted), rule_fixtures::start())
        })
        .is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `after cutting a fallback long run, the run that takes over as
    /// long is not cut too (AC 33)`.
    #[test]
    fn after_cutting_a_fallback_long_run_the_run_that_takes_over_as_long_is_not_cut_too() {
        // No long labels: the strictly largest easy run, 6 mi on day 6, is the long run until the cut
        // takes it to 4 mi.
        let workouts = [
            rule_fixtures::workout(
                1,
                2,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                4,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                6,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    6.0,
                    step_labels::EASY,
                ))],
                "Run 3",
            ),
        ];
        let cut = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &workouts,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start(),
            )
        }));
        assert_eq!(Some(3), cut.target_workout_id);
        let accepted =
            rule_fixtures::plan(&accept(&workouts, &cut), rule_fixtures::danjels(), None);

        assert_eq!(
            WorkoutKind::Long,
            accepted.workouts.first().expect("a workout").kind
        );
        assert!(rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(accepted), rule_fixtures::start())
        })
        .is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `a cut marker counts only for its own report, and only on runs
    /// from the report's start (AC 33)`.
    #[test]
    fn a_cut_marker_counts_only_for_its_own_report_and_only_on_runs_from_the_report_s_start() {
        let workouts = [rule_fixtures::workout(
            1,
            6,
            vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
            "Run 1",
        )];
        let first_cut = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &workouts,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start(),
            )
        }));
        let accepted = accept(&workouts, &first_cut);

        // The first report is resolved; a new one from day 3 cuts the same run again.
        let second = InjuryReport::new(
            rule_fixtures::start() + Duration::days(3),
            "sore knee",
            None,
        );
        let again = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![second],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &accepted,
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start() + Duration::days(3),
            )
        }));
        assert_eq!(Some(1), again.target_workout_id);
        let cut_sum: f64 = rule_fixtures::after_leaves(&again)
            .iter()
            .map(|leaf| leaf.distance_m.expect("a distance step"))
            .kotlin_sum();
        assert!(
            (rule_fixtures::mi(8.0)
                - 2.0 * rule_fixtures::danjels().injury_long_run_cut()
                - cut_sum)
                .abs()
                < 1e-6
        );

        // A run before this report's start that carries the same label (as a cut from an earlier year
        // would) does not block the cut.
        let marked_before = rule_fixtures::workout(
            9,
            -7,
            vec![
                StepNode::Leaf(rule_fixtures::long_mi(6.0)),
                StepNode::Leaf(rule_fixtures::easy_mi(1.0, "injury cut march first")),
            ],
            "Run 9",
        );
        let mut all = vec![marked_before];
        all.extend(workouts);
        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(&all, rule_fixtures::danjels(), None)),
                rule_fixtures::start(),
            )
        });
        let ids: Vec<Option<i64>> = result.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(1)], ids);
    }

    /// Mirrors `InjuryRulesTest.kt`'s `a long run whose easy running cannot lose the whole cut gets an
    /// advisory, not a partial edit (AC 33)`.
    #[test]
    fn a_long_run_whose_easy_running_cannot_lose_the_whole_cut_gets_an_advisory_not_a_partial_edit()
    {
        // Only 1, 1.5 or exactly 2 mi of top-level easy running: not enough to take the 2 mi cut from
        // and keep a step.
        let mostly_reps = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(1.0, step_labels::LONG)),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let partly = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(1.5, step_labels::LONG)),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let exactly = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(2.0, step_labels::LONG)),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];

        for steps in [mostly_reps, partly, exactly] {
            let s = single(&rules_engine::analyse(&AnalysisInput {
                injury_reports: vec![report()],
                ..rule_fixtures::input(
                    Some(rule_fixtures::plan(
                        &[rule_fixtures::workout(1, 6, steps, "Run 1")],
                        rule_fixtures::danjels(),
                        None,
                    )),
                    rule_fixtures::start(),
                )
            }));
            assert_eq!(None, s.target_workout_id);
            assert!(!s.writable);
            assert!(
                s.reason.contains("2.0 mi")
                    && s.reason.contains(&format_short_date(
                        rule_fixtures::start() + Duration::days(6)
                    )),
                "{}",
                s.reason
            );
            assert!(s.proposed_value.is_some());
        }
    }

    /// Mirrors `InjuryRulesTest.kt`'s `an unread first long run gets the cut as an advisory instead of
    /// being skipped (AC 33)`.
    #[test]
    fn an_unread_first_long_run_gets_the_cut_as_an_advisory_instead_of_being_skipped() {
        let unread = PlanWorkout {
            description: Some("8 miles easy".to_string()),
            doc: None,
            ..rule_fixtures::workout(1, 6, vec![], "Long run")
        };
        let s = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(
                Some(rule_fixtures::plan(
                    &[unread],
                    rule_fixtures::danjels(),
                    None,
                )),
                rule_fixtures::start(),
            )
        }));

        assert_eq!(RuleIds::rule(8), s.rule_id);
        assert_eq!(None, s.target_workout_id);
        assert!(!s.writable);
        assert!(
            s.reason.contains("2.0 mi")
                && s.reason.contains(&format_short_date(
                    rule_fixtures::start() + Duration::days(6)
                )),
            "{}",
            s.reason
        );
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 cuts the first long run on or after today when the
    /// report started earlier (AC 33)`.
    #[test]
    fn rule_8_cuts_the_first_long_run_on_or_after_today_when_the_report_started_earlier() {
        let daniels = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    13,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(daniels), rule_fixtures::start() + Duration::days(3))
        });

        let ids: Vec<Option<i64>> = result.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2)], ids);
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 drops hill sprints and hill-only repeat blocks in the
    /// report week and keeps strides (AC 34)`.
    #[test]
    fn rule_8_drops_hill_sprints_and_hill_only_repeat_blocks_in_the_report_week_and_keeps_strides()
    {
        let hill_leaf = LeafStep::new(
            Some(step_labels::HILL_SPRINT),
            Some(8),
            None,
            None,
            rule_fixtures::d_bands().r,
            StepIntensity::Active,
        );
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    2,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Leaf(hill_leaf),
                        StepNode::Repeat(hill_sprints()),
                        StepNode::Repeat(strides()),
                    ],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    10,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 2",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let s = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(plan), rule_fixtures::start())
        }));

        assert_eq!(Some(1), s.target_workout_id);
        assert!(!zones(&s).contains(&Zone::Hill));
        assert_eq!(
            6,
            rule_fixtures::after_leaves(&s)
                .iter()
                .filter(|leaf| leaf.has_label(step_labels::STRIDES))
                .count()
        );
        let after_blocks: Vec<RepeatBlock> = s
            .after
            .as_ref()
            .expect("an edit has an after")
            .steps
            .as_ref()
            .expect("an edit carries steps")
            .iter()
            .filter_map(|node| {
                if let StepNode::Repeat(block) = node {
                    Some(block.clone())
                } else {
                    None
                }
            })
            .collect();
        assert_eq!(vec![strides()], after_blocks);
    }

    /// Mirrors `InjuryRulesTest.kt`'s `rule 8 names its change on each edit, easy running for a
    /// session, the cut for the long run, else dropped hills`.
    #[test]
    fn rule_8_names_its_change_on_each_edit_easy_running_for_a_session_the_cut_for_the_long_run_else_dropped_hills(
    ) {
        let hill_leaf = LeafStep::new(
            Some(step_labels::HILL_SPRINT),
            Some(8),
            None,
            None,
            rule_fixtures::d_bands().r,
            StepIntensity::Active,
        );
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Leaf(hill_leaf),
                    ],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        let result = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..rule_fixtures::input(Some(plan), rule_fixtures::start())
        });
        // Kotlin's `associate { it.targetWorkoutId to it.change }`; map equality ignores order, so the
        // pairs are sorted by id before comparing.
        let mut changes: Vec<(Option<i64>, Option<ProposedChange>)> = result
            .iter()
            .map(|s| (s.target_workout_id, s.change))
            .collect();
        changes.sort_by_key(|(id, _)| *id);
        assert_eq!(
            vec![
                (Some(1), Some(ProposedChange::RunEasy)),
                (Some(2), Some(ProposedChange::DropHills)),
                (Some(3), Some(ProposedChange::Shorten)),
            ],
            changes
        );
    }

    /// Mirrors `InjuryRulesTest.kt`'s `a recent wellness injury score of 2 or more gives one
    /// untargeted confirm advisory beside other rules (AC 35)`.
    #[test]
    fn a_recent_wellness_injury_score_of_2_or_more_gives_one_untargeted_confirm_advisory_beside_other_rules(
    ) {
        let wellness = vec![
            WellnessRecord {
                date: rule_fixtures::start() - Duration::days(10),
                values: HashMap::from([(INJURY_FIELD.to_string(), 1.0)]),
            },
            WellnessRecord {
                date: rule_fixtures::start() - Duration::days(3),
                values: HashMap::from([(INJURY_FIELD.to_string(), 2.0)]),
            },
        ];
        let result = rules_engine::analyse(&AnalysisInput {
            wellness: wellness.clone(),
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
        });
        let confirm = of_rule(&result, RuleIds::INJURY_CONFIRM);

        assert_eq!(1, confirm.len());
        assert_eq!(None, confirm[0].target_workout_id);
        assert!(!of_rule(&result, RuleIds::rule(1)).is_empty());

        // A later record without an injury score does not hide it; one dated today − 4 days is too old.
        let mut masked = wellness;
        masked.push(WellnessRecord {
            date: rule_fixtures::start() - Duration::days(1),
            values: HashMap::from([("hrv".to_string(), 61.0)]),
        });
        assert_eq!(
            1,
            of_rule(
                &rules_engine::analyse(&AnalysisInput {
                    wellness: masked,
                    ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
                }),
                RuleIds::INJURY_CONFIRM
            )
            .len()
        );
        let stale = vec![WellnessRecord {
            date: rule_fixtures::start() - Duration::days(4),
            values: HashMap::from([(INJURY_FIELD.to_string(), 3.0)]),
        }];
        assert!(of_rule(
            &rules_engine::analyse(&AnalysisInput {
                wellness: stale,
                ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
            }),
            RuleIds::INJURY_CONFIRM
        )
        .is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `an old injury score followed by recent scores of 1 gives no
    /// confirm (AC 36)`.
    #[test]
    fn an_old_injury_score_followed_by_recent_scores_of_1_gives_no_confirm() {
        let wellness = vec![
            WellnessRecord {
                date: rule_fixtures::start() - Duration::days(70),
                values: HashMap::from([(INJURY_FIELD.to_string(), 3.0)]),
            },
            WellnessRecord {
                date: rule_fixtures::start() - Duration::days(2),
                values: HashMap::from([(INJURY_FIELD.to_string(), 1.0)]),
            },
            WellnessRecord {
                date: rule_fixtures::start() - Duration::days(1),
                values: HashMap::from([(INJURY_FIELD.to_string(), 1.0)]),
            },
        ];

        assert!(of_rule(
            &rules_engine::analyse(&AnalysisInput {
                wellness,
                ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
            }),
            RuleIds::INJURY_CONFIRM
        )
        .is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `wellness without an injury score gives no injury suggestion
    /// (AC 37)`.
    #[test]
    fn wellness_without_an_injury_score_gives_no_injury_suggestion() {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    7,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 2",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let no_injury = AnalysisInput {
            wellness: vec![
                WellnessRecord {
                    date: rule_fixtures::start() + Duration::days(1),
                    values: HashMap::from([("hrv".to_string(), 55.0)]),
                },
                WellnessRecord {
                    date: rule_fixtures::start() + Duration::days(2),
                    values: HashMap::from([]),
                },
            ],
            completed_workouts: vec![CompletedWorkout {
                workout_id: 1,
                date: rule_fixtures::start(),
            }],
            ..rule_fixtures::input(Some(plan), rule_fixtures::start() + Duration::days(2))
        };
        let injury_rules: Vec<String> = vec![
            RuleIds::INJURY_CONFIRM.to_string(),
            RuleIds::rule(7),
            RuleIds::rule(8),
        ];

        assert!(rules_engine::analyse(&no_injury)
            .iter()
            .all(|s| !injury_rules.contains(&s.rule_id)));
        assert!(rules_engine::analyse(&AnalysisInput {
            wellness: vec![],
            ..no_injury
        })
        .iter()
        .all(|s| !injury_rules.contains(&s.rule_id)));
    }

    /// Mirrors `InjuryRulesTest.kt`'s `an injury score of 2 the day after completed hill sprints drops
    /// hills from future workouts, keeping strides (AC 60)`.
    #[test]
    fn an_injury_score_of_2_the_day_after_completed_hill_sprints_drops_hills_from_future_workouts_keeping_strides(
    ) {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    7,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                        StepNode::Repeat(strides()),
                    ],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    10,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        4.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    14,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 4",
                ),
                rule_fixtures::workout(
                    5,
                    21,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(4.0, step_labels::EASY)),
                        StepNode::Repeat(hill_sprints()),
                    ],
                    "Run 5",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        // The Kotlin local `fun rule7(score, today = START.plusDays(2))`; the default is explicit.
        let rule7 = |score: f64, today: NaiveDate| -> Vec<Suggestion> {
            of_rule(
                &rules_engine::analyse(&AnalysisInput {
                    wellness: vec![WellnessRecord {
                        date: rule_fixtures::start() + Duration::days(1),
                        values: HashMap::from([(INJURY_FIELD.to_string(), score)]),
                    }],
                    completed_workouts: vec![CompletedWorkout {
                        workout_id: 1,
                        date: rule_fixtures::start(),
                    }],
                    ..rule_fixtures::input(Some(plan.clone()), today)
                }),
                RuleIds::rule(7),
            )
        };

        let dropped = rule7(2.0, rule_fixtures::start() + Duration::days(2));

        let ids: Vec<Option<i64>> = dropped.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2), Some(4), Some(5)], ids);
        for s in &dropped {
            assert!(!zones(s).contains(&Zone::Hill));
        }
        assert_eq!(
            6,
            rule_fixtures::after_leaves(dropped.first().expect("dropped cards"))
                .iter()
                .filter(|leaf| leaf.has_label(step_labels::STRIDES))
                .count()
        );
        assert!(rule7(1.0, rule_fixtures::start() + Duration::days(2)).is_empty());

        // The hill workout counts for 14 days after it is completed, not 15.
        let ids_14: Vec<Option<i64>> = rule7(2.0, rule_fixtures::start() + Duration::days(14))
            .iter()
            .map(|s| s.target_workout_id)
            .collect();
        assert_eq!(vec![Some(4), Some(5)], ids_14);
        assert!(rule7(2.0, rule_fixtures::start() + Duration::days(15)).is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `a report stays active until resolved, after which other rules
    /// return (AC 68)`.
    #[test]
    fn a_report_stays_active_until_resolved_after_which_other_rules_return() {
        let base = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
        };
        let active = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..base.clone()
        });
        let resolved = rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![InjuryReport {
                resolved_on: Some(rule_fixtures::start()),
                ..report()
            }],
            ..base
        });

        assert!(
            !active.is_empty() && active.iter().all(|s| s.rule_id == RuleIds::rule(8)),
            "an active report keeps only rule 8 cards"
        );
        assert!(!of_rule(&resolved, RuleIds::rule(1)).is_empty());
        assert!(of_rule(&resolved, RuleIds::rule(8)).is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s `an app injury marker stays active with normal availability and
    /// resolving today ends it`.
    #[test]
    fn an_app_injury_marker_stays_active_with_normal_availability_and_resolving_today_ends_it() {
        let base = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
        };
        let active_id = InjuryCalendarReport::active_id("00000000-0000-0000-0000-000000000001");
        let active = CalendarSpan {
            external_id: Some(active_id.clone()),
            ..CalendarSpan::new(
                70,
                SpanKind::Injured,
                rule_fixtures::start() - Duration::days(1),
                rule_fixtures::start() - Duration::days(1),
                "Calf strain",
                Some("sore calf".to_string()),
                Availability::Normal,
            )
        };
        let resolved = CalendarSpan {
            external_id: InjuryCalendarReport::resolved_id(
                Some(&active_id),
                rule_fixtures::start(),
            ),
            ..active.clone()
        };

        assert!(rules_engine::analyse(&AnalysisInput {
            calendar_spans: vec![active],
            ..base.clone()
        })
        .iter()
        .all(|s| s.rule_id == RuleIds::rule(8)));
        assert!(rules_engine::active_injury(&AnalysisInput {
            calendar_spans: vec![resolved.clone()],
            ..base.clone()
        })
        .is_none());
        assert!(!of_rule(
            &rules_engine::analyse(&AnalysisInput {
                calendar_spans: vec![resolved],
                ..base
            }),
            RuleIds::rule(1)
        )
        .is_empty());
    }

    /// Mirrors `InjuryRulesTest.kt`'s parameterized
    /// `an INJURED or SICK span that has ended behaves as a report resolved on its last day and gives
    /// no rule 8 (§0b AC 33, 34)`, whose four `@CsvSource` rows run as one loop.
    #[test]
    fn an_injured_or_sick_span_that_has_ended_behaves_as_a_report_resolved_on_its_last_day_and_gives_no_rule_8(
    ) {
        for (kind, days_ago) in [
            (SpanKind::Injured, 1i64),
            (SpanKind::Sick, 1),
            (SpanKind::Injured, 15),
            (SpanKind::Sick, 15),
        ] {
            // Ending yesterday, inside the rule 8 window, or 15 days ago, before it.
            let base = AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(20.0)),
                ..rule_fixtures::input(Some(over_ceiling()), rule_fixtures::start())
            };
            let first = rule_fixtures::start() - Duration::days(days_ago + 2);
            let last = rule_fixtures::start() - Duration::days(days_ago);
            let span = CalendarSpan::new(
                70,
                kind,
                first,
                last,
                "Calf strain",
                None,
                // Kotlin's 6-arg call takes the default availability.
                Availability::Unavailable,
            );

            let from_span = rules_engine::analyse(&AnalysisInput {
                calendar_spans: vec![span],
                ..base.clone()
            });

            assert_eq!(
                rules_engine::analyse(&AnalysisInput {
                    injury_reports: vec![InjuryReport::new(first, "calf", Some(last))],
                    ..base.clone()
                }),
                from_span
            );
            assert_eq!(rules_engine::analyse(&base), from_span);
            assert!(!of_rule(&from_span, RuleIds::rule(1)).is_empty());
            assert!(of_rule(&from_span, RuleIds::rule(8)).is_empty());
        }
    }

    /// Mirrors `InjuryRulesTest.kt`'s `a long run advisory driven by a calendar span names the calendar
    /// and otherwise reads as the report's (§0b AC 32)`.
    #[test]
    fn a_long_run_advisory_driven_by_a_calendar_span_names_the_calendar_and_otherwise_reads_as_the_report_s(
    ) {
        let steps = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(1.5, step_labels::LONG)),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let long_run = rule_fixtures::input(
            Some(rule_fixtures::plan(
                &[rule_fixtures::workout(1, 6, steps, "Run 1")],
                rule_fixtures::danjels(),
                None,
            )),
            rule_fixtures::start(),
        );
        let injured = CalendarSpan::new(
            70,
            SpanKind::Injured,
            rule_fixtures::start(),
            rule_fixtures::start() + Duration::days(3),
            "Calf strain",
            None,
            Availability::Unavailable,
        );

        let from_report = single(&rules_engine::analyse(&AnalysisInput {
            injury_reports: vec![report()],
            ..long_run.clone()
        }));
        let from_span = single(&rules_engine::analyse(&AnalysisInput {
            calendar_spans: vec![injured],
            ..long_run
        }));

        assert_eq!(None, from_span.target_workout_id);
        assert_eq!(
            format!("{} (from your intervals.icu calendar)", from_report.reason),
            from_span.reason
        );
    }
}
