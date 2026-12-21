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
    use crate::rule_fixtures;
    use crate::rules_engine;
    use crate::span_kind::SpanKind;
    use crate::suggestion::Suggestion;
    use crate::suggestion_action::SuggestionAction;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_classifier;
    use crate::workout_model::VolumeUnit;
    use crate::workout_model::{step_labels, DistanceUnit, LeafStep, StepIntensity, WorkoutDoc};
    use chrono::{Duration, NaiveDate};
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
            revisable: Revisable::NotBuiltHere,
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
        // The rules-engine half of the case (batch 40): the draft becomes one advisory Limited card.
        let limited: Vec<Suggestion> = rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::LIMITED)
            .collect();
        assert_eq!(1, limited.len(), "exactly one limited suggestion");
        let suggestion = &limited[0];
        assert_eq!(Some(2), suggestion.target_workout_id);
        assert!(
            !suggestion.writable,
            "A workout without a description must remain advisory"
        );
        let later = AnalysisInput {
            today: d(2027, 3, 3),
            ..input.clone()
        };
        assert!(LimitedRule::drafts(&later).is_empty());
    }

    // The limited-day caps, in seconds, as the Kotlin `HALF_HOUR` / `HOUR`.
    const HALF_HOUR: i32 = 1800;
    const HOUR: i32 = 3600;

    /// Week 1, analysed on its Monday, as the Kotlin `today`.
    fn today() -> NaiveDate {
        rule_fixtures::start() + Duration::days(7)
    }

    /// The Kotlin `raceDate`.
    fn race_date() -> NaiveDate {
        rule_fixtures::start() + Duration::days(19)
    }

    /// Week 1, analysed on its Monday: an easy 9 mi run the day before, an easy 4 mi Monday, a T
    /// session Tuesday, easy 6 mi Thursday, easy 5 mi Saturday and a 10 mi long run Sunday, then a
    /// race the next Saturday; ids are 106…119, as the Kotlin `week`.
    fn week() -> AnalysedPlan {
        let workouts = vec![
            rule_fixtures::workout(
                106,
                6,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    9.0,
                    step_labels::EASY,
                ))],
                "Run 106",
            ),
            rule_fixtures::workout(
                107,
                7,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    4.0,
                    step_labels::EASY,
                ))],
                "Run 107",
            ),
            rule_fixtures::workout(
                108,
                8,
                rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                "Run 108",
            ),
            rule_fixtures::workout(
                110,
                10,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    6.0,
                    step_labels::EASY,
                ))],
                "Run 110",
            ),
            rule_fixtures::workout(
                112,
                12,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 112",
            ),
            rule_fixtures::workout(
                113,
                13,
                vec![StepNode::Leaf(rule_fixtures::long_mi(10.0))],
                "Run 113",
            ),
            rule_fixtures::workout(
                119,
                19,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    6.2,
                    step_labels::RACE,
                ))],
                "Run 119",
            ),
        ];
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), Some(race_date()))
    }

    /// A day's cap converted at the slow edge of the plan's E band, floored to 0.1 mi (SPEC AC 51), as
    /// the Kotlin `cap`.
    fn cap(sec: i32) -> f64 {
        progression_rule::cap_volume(
            sec,
            VolumeUnit::DistanceM,
            rule_fixtures::d_bands().e.slow_sec_per_mi,
            DistanceUnit::MI,
        ) as f64
            * progression_rule::rounding_unit(VolumeUnit::DistanceM, DistanceUnit::MI)
    }

    /// A limited span on `day` capped at `cap_sec` seconds with `availability` — the Kotlin defaults
    /// are `capSec = null` and `Availability.LIMITED`, as the Kotlin `limited`.
    fn limited(day: i32, cap_sec: Option<i32>, availability: Availability) -> CalendarSpan {
        let mut span = CalendarSpan::new(
            -1,
            SpanKind::Away,
            rule_fixtures::start() + Duration::days(day as i64),
            rule_fixtures::start() + Duration::days(day as i64),
            "",
            None,
            availability,
        );
        span.cap_sec = cap_sec;
        span
    }

    /// The Limited cards for `spans` on `on` with `plan` — the Kotlin defaults are `on = today` and
    /// `plan = week`, as the Kotlin `cards`.
    fn cards(spans: Vec<CalendarSpan>, on: NaiveDate, plan: AnalysedPlan) -> Vec<Suggestion> {
        let input = AnalysisInput {
            calendar_spans: spans,
            race_date: Some(race_date()),
            ..rule_fixtures::input(Some(plan), on)
        };
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::LIMITED)
            .collect()
    }

    /// The one suggestion, as the Kotlin `single()`.
    fn single(suggestions: &[Suggestion]) -> Suggestion {
        assert_eq!(1, suggestions.len(), "expected exactly one suggestion");
        suggestions[0].clone()
    }

    /// `s`'s single after-step's easy volume in metres, as the Kotlin `easyVolume`.
    fn easy_volume(s: &Suggestion) -> f64 {
        let leaves = rule_fixtures::after_leaves(s);
        assert_eq!(1, leaves.len(), "expected exactly one leaf");
        let step = &leaves[0];
        assert_eq!(Some(step_labels::EASY), step.label.as_deref());
        assert_eq!(Some(rule_fixtures::d_bands().e), step.pace);
        step.distance_m.expect("an easy run carries a distance")
    }

    /// Mirrors `LimitedRuleTest.kt`'s `a long run or session on a limited day is one easy step, the
    /// least of its volume, cap and largest other easy run (AC 80)`.
    #[test]
    fn a_long_run_or_session_on_a_limited_day_is_one_easy_step_the_least_of_its_volume_cap_and_largest_other_easy_run(
    ) {
        // Tuesday's session at a 30 min cap: 2.8 mi, under Thursday's 6 mi.
        let session = single(&cards(
            vec![limited(8, Some(HALF_HOUR), Availability::Limited)],
            today(),
            week(),
        ));
        assert_eq!(Some(108), session.target_workout_id);
        assert_eq!(Some(WorkoutKind::Quality), session.target_kind);
        assert!((cap(HALF_HOUR) - easy_volume(&session)).abs() < 1e-6);
        assert_eq!(Some(ProposedChange::Ease), session.change);
        assert_eq!(Some(SuggestionAction::WorkoutEdit), session.action);
        assert!(session.writable);

        // Sunday's long run: at a 60 min cap, 5.6 mi; with no cap, Thursday's 6 mi, the week's largest other easy run.
        assert!(
            (cap(HOUR)
                - easy_volume(&single(&cards(
                    vec![limited(13, Some(HOUR), Availability::Limited)],
                    today(),
                    week()
                ))))
            .abs()
                < 1e-6
        );
        assert!(
            (rule_fixtures::mi(6.0)
                - easy_volume(&single(&cards(
                    vec![limited(13, None, Availability::Limited)],
                    today(),
                    week()
                ))))
            .abs()
                < 1e-6
        );
        // A cap above both leaves the largest other easy run.
        assert!(
            (rule_fixtures::mi(6.0)
                - easy_volume(&single(&cards(
                    vec![limited(13, Some(2 * HOUR), Availability::Limited)],
                    today(),
                    week()
                ))))
            .abs()
                < 1e-6
        );
    }

    /// Mirrors `LimitedRuleTest.kt`'s `a session smaller than the cap and the week's other easy runs
    /// keeps its own volume as one easy step (AC 80)`.
    #[test]
    fn a_session_smaller_than_the_cap_and_the_week_s_other_easy_runs_keeps_its_own_volume_as_one_easy_step(
    ) {
        // Tuesday's session, under Thursday's 6 mi: with no cap, and under a 2-hour cap.
        let volumes: Vec<f64> = week()
            .workouts
            .iter()
            .filter(|w| w.workout.id == 108)
            .map(|w| w.volume)
            .collect();
        assert_eq!(1, volumes.len(), "exactly one workout 108");
        let own = volumes[0];
        assert!(own < rule_fixtures::mi(6.0) && own < cap(2 * HOUR), "{own}");

        assert!(
            (own - easy_volume(&single(&cards(
                vec![limited(8, None, Availability::Limited)],
                today(),
                week()
            ))))
            .abs()
                < 1e-6
        );
        assert!(
            (own - easy_volume(&single(&cards(
                vec![limited(8, Some(2 * HOUR), Availability::Limited)],
                today(),
                week()
            ))))
            .abs()
                < 1e-6
        );
    }

    /// Mirrors `LimitedRuleTest.kt`'s `an easy run exactly at a limited day's cap gets no card, one just
    /// over it does (AC 81)`.
    #[test]
    fn an_easy_run_exactly_at_a_limited_day_s_cap_gets_no_card_one_just_over_it_does() {
        let at_cap = |extra: f64| {
            let mut workouts: Vec<PlanWorkout> =
                week().workouts.iter().map(|w| w.workout.clone()).collect();
            workouts.push(rule_fixtures::workout(
                111,
                11,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    cap(HALF_HOUR) / METERS_PER_MILE + extra,
                    step_labels::EASY,
                ))],
                "Run 111",
            ));
            rule_fixtures::plan(&workouts, rule_fixtures::danjels(), Some(race_date()))
        };

        assert!(cards(
            vec![limited(11, Some(HALF_HOUR), Availability::Limited)],
            today(),
            at_cap(0.0)
        )
        .is_empty());
        assert_eq!(
            Some(111),
            single(&cards(
                vec![limited(11, Some(HALF_HOUR), Availability::Limited)],
                today(),
                at_cap(0.1)
            ))
            .target_workout_id
        );
    }

    /// Mirrors `LimitedRuleTest.kt`'s `an easy run over a limited day's cap is shortened to it, one at
    /// or under it or without a cap gets no card (AC 81)`.
    #[test]
    fn an_easy_run_over_a_limited_day_s_cap_is_shortened_to_it_one_at_or_under_it_or_without_a_cap_gets_no_card(
    ) {
        let thursday = single(&cards(
            vec![limited(10, Some(HALF_HOUR), Availability::Limited)],
            today(),
            week(),
        ));
        assert_eq!(Some(ProposedChange::Shorten), thursday.change);
        assert!((cap(HALF_HOUR) - thursday.after_volume.expect("an after volume")).abs() < 1e-6);

        // Today's run counts; at 4 mi it is under a 60 min cap's 5.6 mi.
        assert_eq!(
            1,
            cards(
                vec![limited(7, Some(HALF_HOUR), Availability::Limited)],
                today(),
                week()
            )
            .len()
        );
        assert!(cards(
            vec![limited(7, Some(HOUR), Availability::Limited)],
            today(),
            week()
        )
        .is_empty());
        assert!(cards(
            vec![limited(10, None, Availability::Limited)],
            today(),
            week()
        )
        .is_empty());
        // Yesterday's run is past.
        assert!(cards(
            vec![limited(6, Some(HALF_HOUR), Availability::Limited)],
            today(),
            week()
        )
        .is_empty());
    }

    /// Mirrors `LimitedRuleTest.kt`'s `the race on a limited day and a NORMAL or UNAVAILABLE span give
    /// no Limited card (AC 80, 83)`.
    #[test]
    fn the_race_on_a_limited_day_and_a_normal_or_unavailable_span_give_no_limited_card() {
        assert!(cards(
            vec![limited(19, Some(HALF_HOUR), Availability::Limited)],
            today(),
            week()
        )
        .is_empty());
        assert!(cards(
            vec![limited(13, Some(HALF_HOUR), Availability::Normal)],
            today(),
            week()
        )
        .is_empty());
        assert!(cards(
            vec![limited(13, Some(HALF_HOUR), Availability::Unavailable)],
            today(),
            week()
        )
        .is_empty());
        // A Ride-only limited span is an away day (AC 12).
        let mut ride_only = limited(13, Some(HALF_HOUR), Availability::Limited);
        ride_only.can_train_sports = Some(vec!["Ride".to_string()]);
        assert!(cards(vec![ride_only], today(), week()).is_empty());
    }
}
