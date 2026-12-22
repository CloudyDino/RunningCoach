//! §6 rule 0: after six or more days missed, rebuild with easy running — rules/LayoffRule.kt.

use crate::num::KotlinSum;
use std::collections::BTreeSet;

use chrono::{Duration, NaiveDate};

use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::calendar_math::monday_on_or_before;
use crate::date_format::format_short_date;
use crate::date_stretch::{stretches_of, DateStretch};
use crate::goal_move;
use crate::graded_return::{self, ReturnWindow};
use crate::progression_rule;
use crate::revisable::Revisable;
use crate::rule_draft::{easy_leaf_at_pace, own_easy_pace, whole_percent, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::suggestion_action::SuggestionAction;
use crate::time_format::{count_of, format_duration};
use crate::training_method::TrainingMethod;
use crate::volume_format::format_volume;
use crate::workout_model::StepNode;

// Complete weeks before the layoff whose mean sets the return volume.
const PRE_BREAK_WEEKS: i32 = 4;

// The goal card's value when the goal stands, and past four weeks.
const KEEP_GOAL: &str = "keep the race goal";
const NEW_RACE: &str = "choose a new race";

/// Rule 0 for the latest of the `missed_stretches` with at least [`graded_return::LAYOFF_MIN_DAYS`]
/// days, the layoff, when its return window (its length again, from the day after its last) reaches
/// today (AC 38, 42). Every planned run in the window from today becomes one easy step capped per run
/// by the graded return: the pre-break mean week × 50% then 75% after up to 28 days, × 33%, 50% then
/// 75% after more (AC 39, 40, AC 231), never with strides, plus one goal card when a goal is set (AC
/// 41, 84). Without a complete pre-break week only one advisory is given (AC 43), followed by the goal
/// card when a goal is set. A plan realigned around this layoff, whose record stores it, already
/// returns from it, so only the goal card is given (SPEC AC 235); a plan built after it gives no card
/// at all ([`layoff`]).
pub struct LayoffRule;

impl LayoffRule {
    /// Also the Realign card's, for a layoff past four weeks (SPEC AC 137).
    pub const NEW_RACE_ADVICE: &'static str =
        "Too much fitness is lost to race the current goal; choose a new race.";

    /// Also the Away card's: the same graded return and goal move.
    pub const CITATION: &'static str =
        "Daniels' Running Formula ch. 9 (after time off, return at half then three quarters of prior volume; \
         a week off costs little fitness, so move the goal rather than the paces)";

    pub fn rule0(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(layoff) = Self::layoff(input) else {
            return Vec::new();
        };
        let days = layoff.days();
        // A layoff is long enough for a halves or thirds window, so every day of the window has a share.
        let window = ReturnWindow { stretch: layoff };
        // A plan realigned around this layoff already returns from it (SPEC AC 235).
        let Some(plan) = input
            .plan
            .as_ref()
            .filter(|_| !input.plan_intent.realigned_around(layoff))
        else {
            return Self::goal_draft(layoff, input).into_iter().collect();
        };
        let method = &plan.method;
        let Some(mean) = Self::pre_break_mean(input, method, layoff.first) else {
            return Self::no_baseline(layoff, input);
        };

        let share_on = |date: NaiveDate| {
            graded_return::share(&window, date).expect("every day of the window has a share")
        };
        let distance_unit = plan.distance_unit;
        let cap_for = |share: f64| {
            graded_return::cap_from_share(
                share,
                mean,
                input.runs_per_week,
                method.volume_unit(),
                distance_unit,
            ) as f64
                * progression_rule::rounding_unit(method.volume_unit(), distance_unit)
        };
        // A baseline too small to give even the window's first run a whole unit sizes nothing: never
        // propose an empty run.
        if cap_for(share_on(window.first())) <= 0.0 {
            return Self::no_baseline(layoff, input);
        }
        let runs: Vec<RuleDraft> = plan
            .workouts
            .iter()
            .filter(|w| {
                w.date >= window.first().max(input.today)
                    && w.date <= window.last()
                    && w.workout.doc.is_some()
            })
            .filter_map(|workout| {
                let share = share_on(workout.date);
                let cap = cap_for(share);
                let after = vec![StepNode::Leaf(easy_leaf_at_pace(
                    plan,
                    workout.volume.min(cap),
                    own_easy_pace(plan, workout),
                ))];
                if workout
                    .workout
                    .doc
                    .as_ref()
                    .map(|doc| &doc.steps)
                    .is_some_and(|steps| *steps == after)
                {
                    return None;
                }
                let draft = RuleDraft::new(
                    &RuleIds::rule(0),
                    &format!(
                        "Back from {days} missed days: easy running only through {}, this run at most {} \
                         ({}% of the pre-break {} week over {} runs). Pace bands stay as they are.",
                        format_short_date(window.last()),
                        format_volume(method, cap, distance_unit),
                        whole_percent(share),
                        format_volume(method, mean, distance_unit),
                        input.runs_per_week,
                    ),
                    Self::CITATION,
                    Some(workout.clone()),
                    Some(after.clone()),
                    None,
                    None,
                    Some(&layoff.first.to_string()),
                    vec![days.to_string(), format_volume(method, cap, distance_unit)],
                );
                Some(draft)
            })
            .collect();
        let mut result = runs;
        if let Some(goal) = Self::goal_draft(layoff, input) {
            result.push(goal);
        }
        result
    }

    /// The layoff: the latest of the `missed_stretches` with at least
    /// [`graded_return::LAYOFF_MIN_DAYS`] days, when its return window (its length again, from the day
    /// after its last) reaches today and the analysed plan was not built after it
    /// (`PlanIntent.built_after`); else null.
    pub fn layoff(input: &AnalysisInput) -> Option<DateStretch> {
        Self::missed_stretches(input)
            .into_iter()
            .find(|s| s.days() >= graded_return::LAYOFF_MIN_DAYS)
            .filter(|s| {
                ReturnWindow { stretch: *s }.last() >= input.today
                    && !input.plan_intent.built_after(*s, input.today)
            })
    }

    /// Every stretch of consecutive missed days before today in the window, latest first. A day is
    /// missed when it has no counted run or an UNAVAILABLE SICK or INJURED span covers it, run or not
    /// (AC 36, AC 18); holidays, away periods and NORMAL or LIMITED illness spans cover none (AC 38),
    /// and neither does an away stretch the analysed plan was built around, which its record lists
    /// (SPEC AC 74), but for the days of the layoff it was realigned around, which stay missed (AC
    /// 235), nor a day the applied plan prescribes as rest between planned runs that were done
    /// ([`prescribed_rest`], QA-7). Separate stretches never add up: only one stretch can be a layoff.
    /// A stretch reaching the window start has no run before it on record, so it is only kept when a
    /// span covers that first day (the span began before the window).
    pub fn missed_stretches(input: &AnalysisInput) -> Vec<DateStretch> {
        let yesterday = input.today - Duration::days(1);
        let run_days: BTreeSet<NaiveDate> = input
            .activities
            .iter()
            .filter(|a| analytics::counts_for_volume(a))
            .map(|a| a.start_date_local.date())
            .collect();
        let ill_days: BTreeSet<NaiveDate> = input
            .calendar_spans
            .iter()
            .filter(|s| s.stops_training())
            .flat_map(|s| s.days(input.activities_from, yesterday))
            .collect();
        let intent = &input.plan_intent;
        let planned = |day: NaiveDate| {
            intent
                .away_stretches
                .iter()
                .any(|s| day >= s.first && day <= s.last)
                && intent
                    .realigned_layoff
                    .is_none_or(|s| !(day >= s.first && day <= s.last))
        };
        let rest = Self::prescribed_rest(input, &run_days);
        let mut missed = Vec::new();
        let mut day = input.activities_from;
        while day <= yesterday {
            if (ill_days.contains(&day) || (!run_days.contains(&day) && !rest.contains(&day)))
                && !planned(day)
            {
                missed.push(day);
            }
            day += Duration::days(1);
        }
        let mut stretches = stretches_of(&missed);
        stretches.retain(|s| {
            s.first != input.activities_from || ill_days.contains(&input.activities_from)
        });
        stretches.reverse();
        stretches
    }

    /// The days before today the applied plan built here ([`Revisable::Yes`]) prescribes as rest and
    /// the athlete kept to (QA-7): each day from the plan's first day (its requested start, else its
    /// first workout) that holds no workout, when the planned workout before it in the plan, if any,
    /// was run (a counted run on its day, among `run_days`) and so was the one after it, unless that
    /// one is not due yet (today or later). A Post-race plan's prescribed rest starts the day after
    /// its race ([`PlanIntent`'s `recovery_from`]), so the run-free days between the race and a plan
    /// starting later are kept rest too (batch A COR-5). A Post-race plan's run-free days, and any
    /// other day the plan leaves empty, are then not missed; a planned run not done leaves the empty
    /// days beside it missed, so a real layoff counts in full.
    fn prescribed_rest(
        input: &AnalysisInput,
        run_days: &BTreeSet<NaiveDate>,
    ) -> BTreeSet<NaiveDate> {
        let Some(plan) = input
            .plan
            .as_ref()
            .filter(|_| input.revisable == Revisable::Yes)
        else {
            return BTreeSet::new();
        };
        let mut planned: Vec<NaiveDate> = plan.workouts.iter().map(|w| w.date).collect();
        planned.sort();
        planned.dedup();
        if planned.is_empty() {
            return BTreeSet::new();
        }
        let start = plan.requested_start_date.unwrap_or(planned[0]);
        let first = input
            .plan_intent
            .recovery_from
            .map(|r| r + Duration::days(1))
            .filter(|f| *f < start)
            .unwrap_or(start);
        let yesterday = input.today - Duration::days(1);
        let done = |day: NaiveDate| day >= input.today || run_days.contains(&day);
        let mut rest = BTreeSet::new();
        let mut day = first;
        while day <= yesterday {
            // Kotlin's `binarySearch` returns -(insertion point) - 1 when absent; the day is rest when
            // it is absent and the planned workouts around it were done (or are not due yet).
            if let Err(insertion) = planned.binary_search(&day) {
                let before_ok = insertion
                    .checked_sub(1)
                    .and_then(|i| planned.get(i))
                    .is_none_or(|&d| done(d));
                let after_ok = planned.get(insertion).is_none_or(|&d| done(d));
                if before_ok && after_ok {
                    rest.insert(day);
                }
            }
            day += Duration::days(1);
        }
        rest
    }

    /// Mean volume of the up to four complete Monday–Sunday weeks right before `layoff_start` inside
    /// the window; null if none. A realigned plan returns from the layoff at it too (SPEC AC 135).
    pub fn pre_break_mean(
        input: &AnalysisInput,
        method: &TrainingMethod,
        layoff_start: NaiveDate,
    ) -> Option<f64> {
        let last_week = monday_on_or_before(layoff_start) - Duration::weeks(1);
        let weeks: Vec<_> = analytics::weekly_volumes(
            &input.activities,
            last_week - Duration::weeks((PRE_BREAK_WEEKS - 1) as i64),
            last_week,
        )
        .into_iter()
        .filter(|w| w.week_start >= input.activities_from)
        .collect();
        if weeks.is_empty() {
            return None;
        }
        Some(
            weeks
                .iter()
                .map(|w| w.volume(method.volume_unit()))
                .kotlin_sum()
                / weeks.len() as f64,
        )
    }

    /// The goal card, or null with no goal set: there is no goal to move. It moves the goal 1% per
    /// full week missed from the goal before this layoff, rounded half-up to the whole second, and
    /// accepting stores it (AC 84); a goal that already allows for the weeks missed, or a layoff past
    /// four weeks, leaves nothing to accept. The goal before this layoff is the stored one when it was
    /// moved for a layoff sharing a day with this one, so the same days never move the goal twice,
    /// however this layoff's first or last day has shifted since.
    fn goal_draft(layoff: DateStretch, input: &AnalysisInput) -> Option<RuleDraft> {
        let goal = input.goal_time_sec?;
        let weeks = goal_move::weeks_away(layoff.days());
        let weeks_missed = format!("{} missed", count_of(weeks as i64, "full week"));
        let current = format!("Goal {}", format_duration(goal as i64));
        let detail = format!(
            "{weeks_missed} ({} days, {} to {})",
            layoff.days(),
            format_short_date(layoff.first),
            format_short_date(layoff.last)
        );
        if layoff.days() > goal_move::NEW_RACE_AFTER_DAYS {
            return Some(Self::goal_card(
                layoff,
                format!("{current}, {detail}. {}", Self::NEW_RACE_ADVICE),
                current,
                NEW_RACE.to_string(),
                goal,
                None,
            ));
        }
        let (line, update) = goal_move::for_stretch(goal, input.goal_before_layoff.clone(), layoff);
        let Some(update) = update else {
            return Some(Self::goal_card(
                layoff,
                format!("{}, {detail}.", line.text),
                current,
                KEEP_GOAL.to_string(),
                goal,
                None,
            ));
        };
        Some(Self::goal_card(
            layoff,
            format!("{}, {detail}. Pace bands stay as they are.", line.text),
            current,
            format_duration(update.goal_sec as i64),
            goal,
            Some(SuggestionAction::StoreGoal { update }),
        ))
    }

    /// A goal card for `layoff`; the `goal` it compared is part of its fingerprint.
    fn goal_card(
        layoff: DateStretch,
        reason: String,
        current: String,
        proposed: String,
        goal: i32,
        action: Option<SuggestionAction>,
    ) -> RuleDraft {
        let mut draft = RuleDraft::new(
            &RuleIds::rule(0),
            &reason,
            Self::CITATION,
            None,
            None,
            Some(&current),
            Some(&proposed),
            None,
            vec![
                layoff.first.to_string(),
                layoff.days().to_string(),
                goal.to_string(),
            ],
        );
        draft.action = action;
        draft
    }

    /// The advisory for a layoff with no pre-break week to size the return from (AC 43), then the goal
    /// card when a goal is set.
    fn no_baseline(layoff: DateStretch, input: &AnalysisInput) -> Vec<RuleDraft> {
        let advisory = RuleDraft::new(
            &RuleIds::rule(0),
            &format!(
                "{} days missed ({} to {}), but no complete week of running before them to size the \
                 return from: run easy only for the next {} days and build gradually.",
                layoff.days(),
                format_short_date(layoff.first),
                format_short_date(layoff.last),
                layoff.days(),
            ),
            Self::CITATION,
            None,
            None,
            Some(&format!(
                "{} missed days, no pre-break week on record",
                layoff.days()
            )),
            Some(&format!("easy running only for {} days", layoff.days())),
            None,
            vec![layoff.first.to_string(), layoff.days().to_string()],
        );
        let mut result = vec![advisory];
        if let Some(goal) = Self::goal_draft(layoff, input) {
            result.push(goal);
        }
        result
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::analysed_plan::AnalysedPlan;
    use crate::availability::Availability;
    use crate::calendar_span::CalendarSpan;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::goal_before_layoff::{GoalBeforeLayoff, GoalUpdate};
    use crate::plan_intent::PlanIntent;
    use crate::plan_type::PlanType;
    use crate::plan_workout::PlanWorkout;
    use crate::rule_fixtures;
    use crate::rules_engine;
    use crate::run_activity::RunActivity;
    use crate::span_kind::SpanKind;
    use crate::suggestion::Suggestion;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_classifier;
    use crate::workout_model::DistanceUnit;
    use crate::workout_model::{step_labels, LeafStep, PaceBand, StepIntensity, Zone};
    use chrono::NaiveTime;
    use chrono::{Datelike, Weekday};
    use std::collections::BTreeMap;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn run_on(y: i32, m: u32, day: u32) -> RunActivity {
        RunActivity {
            id: format!("{y}-{m}-{day}"),
            start_date_local: chrono::NaiveDateTime::new(
                d(y, m, day),
                NaiveTime::from_hms_opt(9, 0, 0).expect("a real time"),
            ),
            r#type: Some("Run".to_string()),
            distance_m: Some(5000.0),
            moving_time_sec: Some(1800),
            elapsed_time_sec: Some(1800),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    /// Mirrors `LayoffRuleCommonTest.kt`'s `prescribed rest depends on the surrounding planned runs`.
    #[test]
    fn prescribed_rest_depends_on_the_surrounding_planned_runs() {
        let start = d(2027, 3, 1);
        let today = d(2027, 3, 5);
        let workouts = vec![
            PlanWorkout {
                id: 1,
                folder_id: 10,
                day: 0,
                name: "Run".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 2,
                folder_id: 10,
                day: 4,
                name: "Run".to_string(),
                description: None,
                doc: None,
            },
        ];
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start),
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

        let activities = vec![run_on(2027, 2, 28), run_on(2027, 3, 1)];
        let input = AnalysisInput {
            today,
            plan: Some(plan),
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: None,
            activities: activities.clone(),
            activities_from: d(2027, 2, 28),
            wellness: vec![],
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
            plan_week_limits: std::collections::BTreeMap::new(),
            chains_per_run: false,
            race_days: std::collections::BTreeMap::new(),
        };
        assert!(LayoffRule::missed_stretches(&input).is_empty());
        let without_last_run = AnalysisInput {
            activities: activities.iter().take(1).cloned().collect(),
            ..input.clone()
        };
        assert_eq!(
            vec![DateStretch::new(start, d(2027, 3, 4))],
            LayoffRule::missed_stretches(&without_last_run)
        );
    }

    // A run hand-repaced this much slower than the plan's easy band, as the Kotlin
    // `OWN_PACE_OFFSET_SEC`.
    const OWN_PACE_OFFSET_SEC: f64 = 20.0;

    // A 52:00 goal, in seconds, as the Kotlin `GOAL_52_00`.
    const GOAL_52_00: i32 = 3120;

    /// Before the break: 5 mi (50 min) every Monday, Wednesday, Friday and Sunday, so each complete
    /// week is 20 mi or 200 min over 4 runs. The last run is Wednesday 2027-03-03; the gap starts the
    /// next day, as the Kotlin `preFrom`.
    fn pre_from() -> NaiveDate {
        d(2027, 1, 4)
    }

    /// The Kotlin `lastRun`.
    fn last_run() -> NaiveDate {
        d(2027, 3, 3)
    }

    /// The Kotlin `layoffStart`.
    fn layoff_start() -> NaiveDate {
        last_run() + Duration::days(1)
    }

    /// The Kotlin `gapEnd`.
    fn gap_end(gap: i32) -> NaiveDate {
        last_run() + Duration::days(gap as i64)
    }

    /// A run on `date` at 07:00, `distance_m` metres — the Kotlin default `mi(5.0)`, as the Kotlin
    /// `run`.
    fn run(date: NaiveDate, distance_m: Option<f64>) -> RunActivity {
        RunActivity {
            id: format!("a{date}"),
            start_date_local: chrono::NaiveDateTime::new(
                date,
                NaiveTime::from_hms_opt(7, 0, 0).expect("a real time"),
            ),
            r#type: Some("Run".to_string()),
            distance_m,
            moving_time_sec: Some(3000),
            elapsed_time_sec: Some(3000),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    /// The runs on each run day (Monday, Wednesday, Friday, Sunday) from [`pre_from`] up to `until`
    /// (inclusive when `until_inclusive`), as the Kotlin
    /// `generateSequence(preFrom) { it.plusDays(1) }.takeWhile { … }.filter { it.dayOfWeek in runDays }
    /// .map { run(it) }.toList()`.
    fn runs_up_to(until: NaiveDate, until_inclusive: bool) -> Vec<RunActivity> {
        let mut out = vec![];
        let mut day = pre_from();
        loop {
            let keep = if until_inclusive {
                day <= until
            } else {
                day < until
            };
            if !keep {
                break;
            }
            if matches!(
                day.weekday(),
                Weekday::Mon | Weekday::Wed | Weekday::Fri | Weekday::Sun
            ) {
                out.push(run(day, Some(rule_fixtures::mi(5.0))));
            }
            day += Duration::days(1);
        }
        out
    }

    /// The Kotlin `preBreak`.
    fn pre_break() -> Vec<RunActivity> {
        runs_up_to(last_run(), true)
    }

    /// The pre-break runs, a `gap`-day break, then a run on each of the `runs_after` days after it, as
    /// the Kotlin `activities`.
    fn activities(gap: i32, runs_after: i32) -> Vec<RunActivity> {
        let mut out = pre_break();
        for i in 1..=runs_after {
            out.push(run(
                gap_end(gap) + Duration::days(i as i64),
                Some(rule_fixtures::mi(5.0)),
            ));
        }
        out
    }

    /// An easy 4 mi run every day from 2027-03-11 (day 10) to 2027-04-10 (day 40); ids are days, as
    /// the Kotlin `daniels`.
    fn daniels() -> AnalysedPlan {
        let workouts: Vec<PlanWorkout> = (10..=40)
            .map(|day| {
                rule_fixtures::workout(
                    day as i64,
                    day,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        4.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {day}"),
                )
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// Rule 0's suggestions for `input(plan, today)` with `activities`, `runsPerWeek = 4`, the Kotlin
    /// defaults `plan = daniels`, `activitiesFrom = preFrom`, `spans = emptyList()`, `goal = null`,
    /// `goalBefore = null` and `intent = PlanIntent.NONE`, as the Kotlin `analyse`.
    #[allow(clippy::too_many_arguments)]
    fn analyse(
        activities: Vec<RunActivity>,
        today: NaiveDate,
        plan: AnalysedPlan,
        activities_from: NaiveDate,
        spans: Vec<CalendarSpan>,
        goal: Option<i32>,
        goal_before: Option<GoalBeforeLayoff>,
        intent: PlanIntent,
    ) -> Vec<Suggestion> {
        let input = AnalysisInput {
            activities,
            activities_from,
            runs_per_week: 4,
            calendar_spans: spans,
            goal_time_sec: goal,
            goal_before_layoff: goal_before,
            plan_intent: intent,
            ..rule_fixtures::input(Some(plan), today)
        };
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(0))
            .collect()
    }

    /// The suggestions that target a workout, as the Kotlin `targeted`.
    fn targeted(suggestions: &[Suggestion]) -> Vec<Suggestion> {
        suggestions
            .iter()
            .filter(|s| s.target_workout_id.is_some())
            .cloned()
            .collect()
    }

    /// The targeted suggestions' workout ids, as the Kotlin `targeted().map { it.targetWorkoutId }`.
    fn ids(suggestions: &[Suggestion]) -> Vec<i64> {
        targeted(suggestions)
            .iter()
            .map(|s| {
                s.target_workout_id
                    .expect("a targeted suggestion targets a workout")
            })
            .collect()
    }

    /// The one suggestion for which `pred` holds, as the Kotlin `single { … }`.
    fn single_by(suggestions: &[Suggestion], pred: impl Fn(&Suggestion) -> bool) -> Suggestion {
        let found: Vec<&Suggestion> = suggestions.iter().filter(|s| pred(s)).collect();
        assert_eq!(1, found.len(), "expected exactly one matching suggestion");
        found[0].clone()
    }

    /// The one leaf of `s`'s proposal, as the Kotlin `afterLeaves(s).single()`.
    fn single_leaf(s: &Suggestion) -> LeafStep {
        let leaves = rule_fixtures::after_leaves(s);
        assert_eq!(1, leaves.len(), "expected exactly one leaf");
        leaves.into_iter().next().expect("one leaf")
    }

    /// Each targeted suggestion's single after-step distance in metres, by target id, as the Kotlin
    /// `distances`.
    fn distances(suggestions: &[Suggestion]) -> BTreeMap<i64, f64> {
        targeted(suggestions)
            .iter()
            .map(|s| {
                let id = s
                    .target_workout_id
                    .expect("a targeted suggestion targets a workout");
                (
                    id,
                    single_leaf(s)
                        .distance_m
                        .expect("an easy run carries a distance"),
                )
            })
            .collect()
    }

    /// What accepting `s` stores as the plan's goal, if it is a goal card with a goal to move, as the
    /// Kotlin `goalUpdate`.
    fn goal_update(s: &Suggestion) -> Option<&GoalUpdate> {
        match &s.action {
            Some(SuggestionAction::StoreGoal { update }) => Some(update),
            _ => None,
        }
    }

    /// The goal card for a `gap`-day layoff two days after it, the plan's goal being `goal` (moved
    /// from `goal_before`), as the Kotlin `goalCard`.
    fn goal_card(gap: i32, goal: Option<i32>, goal_before: Option<GoalBeforeLayoff>) -> Suggestion {
        single_by(
            &analyse(
                activities(gap, 1),
                gap_end(gap) + Duration::days(2),
                daniels(),
                pre_from(),
                vec![],
                goal,
                goal_before,
                PlanIntent::NONE,
            ),
            |s| s.target_workout_id.is_none(),
        )
    }

    /// A calendar span `first` to `last`, as the Kotlin `span` (the Kotlin default availability is
    /// `Availability.UNAVAILABLE`).
    fn span(
        kind: SpanKind,
        first: NaiveDate,
        last: NaiveDate,
        availability: Availability,
    ) -> CalendarSpan {
        CalendarSpan::new(70, kind, first, last, "Flu", None, availability)
    }

    /// The latest stretch of missed days on 1 Dec 2026 (0 with none), with a run on each of
    /// `run_days`, `spans` on the calendar and the window from `activities_from` (the Kotlin default
    /// `nov(1)`), as the Kotlin `missedDays`.
    fn missed_days(
        run_days: &[NaiveDate],
        spans: Vec<CalendarSpan>,
        activities_from: NaiveDate,
    ) -> i32 {
        let today = d(2026, 12, 1);
        let input = AnalysisInput {
            activities: run_days
                .iter()
                .map(|&day| run(day, Some(rule_fixtures::mi(5.0))))
                .collect(),
            activities_from,
            calendar_spans: spans,
            ..rule_fixtures::input(None, today)
        };
        LayoffRule::missed_stretches(&input)
            .first()
            .map(|s| s.days())
            .unwrap_or(0)
    }

    /// The Kotlin `nov`.
    fn nov(day: u32) -> NaiveDate {
        d(2026, 11, day)
    }

    /// Rule 0's suggestions on `today` with no plan, a run on each of `run_days` since 1 Jun 2026 and
    /// `spans` on the calendar; a goal is set, so a layoff always gives its goal card, as the Kotlin
    /// `rule0`.
    fn rule0(
        today: NaiveDate,
        run_days: &[NaiveDate],
        spans: Vec<CalendarSpan>,
    ) -> Vec<Suggestion> {
        let input = AnalysisInput {
            activities: run_days
                .iter()
                .map(|&day| run(day, Some(rule_fixtures::mi(5.0))))
                .collect(),
            activities_from: d(2026, 6, 1),
            calendar_spans: spans,
            goal_time_sec: Some(GOAL_52_00),
            ..rule_fixtures::input(None, today)
        };
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(0))
            .collect()
    }

    /// Every day from 1 Jun 2026 to the day before `today`, but `except`, as the Kotlin `dailyRuns`.
    fn daily_runs(today: NaiveDate, except: &BTreeSet<NaiveDate>) -> Vec<NaiveDate> {
        let mut out = vec![];
        let mut day = d(2026, 6, 1);
        while day < today {
            if !except.contains(&day) {
                out.push(day);
            }
            day += Duration::days(1);
        }
        out
    }

    /// A plan built here and applied from `requested_start`, holding an easy 4 mi run on each of
    /// `days`; ids are days, as the Kotlin `applied`.
    fn applied(requested_start: NaiveDate, days: Vec<NaiveDate>) -> AnalysedPlan {
        let folder = FolderSnapshot {
            id: rule_fixtures::FOLDER_ID,
            name: "Recovery".to_string(),
            start_date: Some(rule_fixtures::start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let workouts: Vec<PlanWorkout> = days
            .iter()
            .map(|day| {
                let offset = (*day - rule_fixtures::start()).num_days() as i32;
                rule_fixtures::workout(
                    offset as i64,
                    offset,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        4.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {offset}"),
                )
            })
            .collect();
        workout_classifier::classify(
            &folder,
            &workouts,
            &rule_fixtures::danjels(),
            None,
            &workout_classifier::labelled_paces(&workouts),
            Some(requested_start),
            false,
            DistanceUnit::MI,
            false,
        )
    }

    /// Rule 0's suggestions for `plan` with `activities`, `runsPerWeek = 4` and `revisable` (the
    /// Kotlin default `Revisable.YES`), as the Kotlin `analyseApplied`.
    fn analyse_applied(
        plan: &AnalysedPlan,
        activities: Vec<RunActivity>,
        today: NaiveDate,
        revisable: Revisable,
    ) -> Vec<Suggestion> {
        let input = AnalysisInput {
            activities,
            activities_from: pre_from(),
            runs_per_week: 4,
            revisable,
            ..rule_fixtures::input(Some(plan.clone()), today)
        };
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(0))
            .collect()
    }

    /// The reason fragment `miles` of cap stands for, as the Kotlin `percents`.
    fn percent_for(miles: f64) -> &'static str {
        match miles {
            1.6 => "(33% of",
            2.5 => "(50% of",
            3.7 => "(75% of",
            _ => panic!("unknown cap {miles}"),
        }
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a 6+ day gap, ongoing or recently ended, makes every run in the
    /// return window from today one easy step (AC 38)`.
    #[test]
    fn a_6_day_gap_ongoing_or_recently_ended_makes_every_run_in_the_return_window_from_today_one_easy_step(
    ) {
        // Ended: 10 days, 03-04 to 03-13, runs again from 03-14; window 03-14 to 03-23, clipped to today 03-17.
        let ended = analyse(
            activities(10, 3),
            d(2027, 3, 17),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );
        assert_eq!((16..=22).collect::<Vec<i64>>(), ids(&ended));

        // Ongoing: no run from 03-04 through yesterday 03-11, so 8 days; window 03-12 to 03-19.
        let ongoing = analyse(
            pre_break(),
            d(2027, 3, 12),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );
        assert_eq!((11..=18).collect::<Vec<i64>>(), ids(&ongoing));

        // A 10-day gap ending 03-13 has a window through 03-23; from 03-24 on it is over.
        assert!(analyse(
            activities(10, 10),
            d(2027, 3, 24),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
        // On 03-23, the window's last day, it still applies.
        assert_eq!(
            vec![22],
            ids(&analyse(
                activities(10, 9),
                d(2027, 3, 23),
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            ))
        );

        for s in ended
            .iter()
            .chain(ongoing.iter())
            .filter(|s| s.target_workout_id.is_some())
        {
            let step = single_leaf(s);
            assert_eq!(Some(step_labels::EASY), step.label.as_deref());
            assert_eq!(StepIntensity::Active, step.intensity);
        }
    }

    /// Mirrors `LayoffRuleTest.kt`'s `return runs cap at 50 then 75 percent of pre-break weekly volume
    /// per run, rounded down (AC 39)`.
    #[test]
    fn return_runs_cap_at_50_then_75_percent_of_pre_break_weekly_volume_per_run_rounded_down() {
        // Ended 10-day gap: 03-14 to 03-18 at 20 mi × 0.50 / 4 = 2.5 mi, then 20 × 0.75 / 4 = 3.75 → 3.7 mi.
        let ended = distances(&analyse(
            activities(10, 3),
            d(2027, 3, 17),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));
        for id in 16..=17 {
            assert!(
                (rule_fixtures::mi(2.5) - ended[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }
        for id in 18..=22 {
            assert!(
                (rule_fixtures::mi(3.7) - ended[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }

        // Ongoing 8-day gap: first ceil(8/2) = 4 days, 03-12 to 03-15, at the half cap.
        let ongoing = distances(&analyse(
            pre_break(),
            d(2027, 3, 12),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));
        for id in 11..=14 {
            assert!(
                (rule_fixtures::mi(2.5) - ongoing[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }
        for id in 15..=18 {
            assert!(
                (rule_fixtures::mi(3.7) - ongoing[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }

        // Odd 7-day gap: ceil(7/2) = 4 days, 03-11 to 03-14, at the half cap.
        let odd = distances(&analyse(
            activities(7, 1),
            gap_end(7) + Duration::days(1),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));
        for id in 10..=13 {
            assert!(
                (rule_fixtures::mi(2.5) - odd[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }
        for id in 14..=16 {
            assert!(
                (rule_fixtures::mi(3.7) - odd[&id]).abs() < 1e-6,
                "workout {id}"
            );
        }

        // Singles: 200 min weeks give 25 min, then 37.5 → 37 whole minutes.
        let singles = rule_fixtures::plan(
            &(10..=40)
                .map(|day| {
                    rule_fixtures::workout(
                        day as i64,
                        day,
                        vec![StepNode::Leaf(rule_fixtures::easy_min(
                            40,
                            step_labels::EASY,
                        ))],
                        &format!("Run {day}"),
                    )
                })
                .collect::<Vec<_>>(),
            rule_fixtures::singles(),
            None,
        );
        let minutes: BTreeMap<i64, Option<i32>> = targeted(&analyse(
            activities(10, 3),
            d(2027, 3, 17),
            singles,
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ))
        .iter()
        .map(|s| {
            (
                s.target_workout_id
                    .expect("a targeted suggestion targets a workout"),
                single_leaf(s).duration_sec,
            )
        })
        .collect();
        assert_eq!(Some(25 * 60), minutes[&16]);
        assert_eq!(Some(37 * 60), minutes[&18]);
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a layoff over 28 days caps return runs at 33, 50 then 75 percent,
    /// floored, with no strides (AC 231)`.
    #[test]
    fn a_layoff_over_28_days_caps_return_runs_at_33_50_then_75_percent_floored_with_no_strides() {
        // No run from 03-04 through 04-07, 35 days; the window is 04-08 (day 38) to 05-12 (day 72).
        let today = d(2027, 4, 8);
        let long = rule_fixtures::plan(
            &(38..=80)
                .map(|day| {
                    rule_fixtures::workout(
                        day as i64,
                        day,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            4.0,
                            step_labels::EASY,
                        ))],
                        &format!("Run {day}"),
                    )
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );

        let suggestions = targeted(&analyse(
            pre_break(),
            today,
            long,
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));

        // 20 mi × 0.33 / 4 = 1.65 → 1.6 mi; × 0.50 / 4 = 2.5 mi; × 0.75 / 4 = 3.75 → 3.7 mi.
        let mut expected: BTreeMap<i64, f64> = BTreeMap::new();
        for id in 38..=49 {
            expected.insert(id, 1.6);
        }
        for id in 50..=61 {
            expected.insert(id, 2.5);
        }
        for id in 62..=72 {
            expected.insert(id, 3.7);
        }
        let got = distances(&suggestions);
        assert_eq!(
            expected.keys().collect::<BTreeSet<_>>(),
            got.keys().collect::<BTreeSet<_>>()
        );
        for (&id, &distance) in &got {
            assert!(
                (rule_fixtures::mi(expected[&id]) - distance).abs() < 1e-6,
                "workout {id}"
            );
        }
        for s in &suggestions {
            let percent = percent_for(expected[&s.target_workout_id.expect("targeted")]);
            assert!(s.reason.contains(percent), "{}", s.reason);
            let leaves = rule_fixtures::after_leaves(s);
            assert_eq!(1, leaves.len(), "expected exactly one leaf");
            assert_eq!(
                Some(step_labels::EASY),
                leaves[0].label.as_deref(),
                "{leaves:?}"
            );
        }
    }

    /// Mirrors `LayoffRuleTest.kt`'s `rule 0 keeps a run's own easy pace when it differs from the
    /// plan's usual one`.
    #[test]
    fn rule_0_keeps_a_runs_own_easy_pace_when_it_differs_from_the_plans_usual_one() {
        let today = d(2027, 3, 17);
        let target = targeted(&analyse(
            activities(10, 3),
            today,
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ))
        .first()
        .expect("at least one targeted suggestion")
        .target_workout_id
        .expect("a targeted suggestion targets a workout");
        let bands = rule_fixtures::d_bands();
        let own = PaceBand::new(
            bands.e.fast_sec_per_mi + OWN_PACE_OFFSET_SEC,
            bands.e.slow_sec_per_mi + OWN_PACE_OFFSET_SEC,
        );
        let plan = rule_fixtures::plan(
            &(10..=40)
                .map(|day| {
                    let step = rule_fixtures::easy_mi(4.0, step_labels::EASY);
                    let step = if day as i64 == target {
                        LeafStep {
                            pace: Some(own),
                            ..step
                        }
                    } else {
                        step
                    };
                    rule_fixtures::workout(
                        day as i64,
                        day,
                        vec![StepNode::Leaf(step)],
                        &format!("Run {day}"),
                    )
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );

        let suggestions = targeted(&analyse(
            activities(10, 3),
            today,
            plan.clone(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));

        assert_eq!(
            bands.e,
            plan.paces
                .get(&Zone::E)
                .copied()
                .expect("the plan has an E band")
        );
        let target_suggestion = single_by(&suggestions, |s| s.target_workout_id == Some(target));
        assert!(rule_fixtures::after_leaves(&target_suggestion)
            .iter()
            .all(|leaf| leaf.pace == Some(own)));
        assert!(suggestions
            .iter()
            .filter(|s| s.target_workout_id != Some(target))
            .all(|s| rule_fixtures::after_leaves(s)
                .iter()
                .all(|leaf| leaf.pace == Some(bands.e))));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `rule 0 keeps the easy pace band and changes no band (AC 40)`.
    #[test]
    fn rule_0_keeps_the_easy_pace_band_and_changes_no_band() {
        let suggestions = targeted(&analyse(
            activities(10, 3),
            d(2027, 3, 17),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        ));

        assert!(!suggestions.is_empty());
        for s in &suggestions {
            for leaf in rule_fixtures::after_leaves(s) {
                assert_eq!(Some(rule_fixtures::d_bands().e), leaf.pace);
            }
        }
        assert_eq!(
            Some(rule_fixtures::d_bands().e),
            daniels().paces.get(&Zone::E).copied()
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `the goal card moves the goal 1 percent per full week missed, or
    /// asks for a new race past 28 days (AC 41)`.
    #[test]
    fn the_goal_card_moves_the_goal_1_percent_per_full_week_missed_or_asks_for_a_new_race_past_28_days(
    ) {
        let goal = |gap: i32| goal_card(gap, Some(GOAL_52_00), None);

        assert_eq!(
            goal(6).proposed_value.as_deref(),
            Some("keep the race goal")
        );
        assert_eq!(goal(10).proposed_value.as_deref(), Some("52:32"));
        assert_eq!(goal(21).proposed_value.as_deref(), Some("53:34"));
        assert_eq!(goal(28).proposed_value.as_deref(), Some("54:05"));
        assert_eq!(
            goal(29).proposed_value.as_deref(),
            Some("choose a new race")
        );
        assert_eq!(
            goal(35).proposed_value.as_deref(),
            Some("choose a new race")
        );
        assert!(goal(10).current_value.is_some());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with a goal the card shows the goal moved 1 percent per full week
    /// missed and its goal update is the moved goal (§0d AC 84)`.
    #[test]
    fn with_a_goal_the_card_shows_the_goal_moved_1_percent_per_full_week_missed_and_its_goal_update_is_the_moved_goal(
    ) {
        let card = goal_card(10, Some(GOAL_52_00), None);

        assert_eq!(
            "Goal 52:00 → 52:32, 1 full week missed (10 days, Thu 4 Mar to Sat 13 Mar). Pace bands stay as they are.",
            card.reason
        );
        assert_eq!(card.current_value.as_deref(), Some("Goal 52:00"));
        assert_eq!(card.proposed_value.as_deref(), Some("52:32"));
        assert_eq!(
            Some(&GoalUpdate {
                goal_sec: 3152,
                from: GoalBeforeLayoff {
                    layoff_start: layoff_start(),
                    goal_sec: GOAL_52_00,
                    layoff_last: gap_end(10),
                },
            }),
            goal_update(&card)
        );
        assert!(card.writable);
    }

    /// Mirrors `LayoffRuleTest.kt`'s `the moved goal rounds up to the slower whole second and is shown
    /// as h_mm_ss from an hour (§0d AC 84)`.
    #[test]
    fn the_moved_goal_rounds_up_to_the_slower_whole_second_and_is_shown_as_h_mm_ss_from_an_hour() {
        // 52:30 × 1.01 = 53:01.5, up to 53:02; 52:29 × 1.01 = 53:00.49, up to 53:01.
        assert_eq!(
            goal_update(&goal_card(10, Some(3150), None)).map(|u| u.goal_sec),
            Some(3182)
        );
        assert_eq!(
            goal_update(&goal_card(10, Some(3149), None)).map(|u| u.goal_sec),
            Some(3181)
        );
        // 54:10 × 1.01 = 54:41.5, up to 54:42 (3283); half-to-even rounding would give 54:41 (3282).
        assert_eq!(
            goal_update(&goal_card(10, Some(3250), None)).map(|u| u.goal_sec),
            Some(3283)
        );
        // 1:27:40 × 1.03 = 1:30:17.8, up to 1:30:18.
        let hours = goal_card(21, Some(5260), None);
        assert_eq!(hours.current_value.as_deref(), Some("Goal 1:27:40"));
        assert_eq!(hours.proposed_value.as_deref(), Some("1:30:18"));
        assert!(
            hours
                .reason
                .starts_with("Goal 1:27:40 → 1:30:18, 3 full weeks missed"),
            "{}",
            hours.reason
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `an accepted goal is moved again only for the weeks missed since,
    /// from the goal before the layoff (§0d AC 85)`.
    #[test]
    fn an_accepted_goal_is_moved_again_only_for_the_weeks_missed_since_from_the_goal_before_the_layoff(
    ) {
        let accepted = goal_update(&goal_card(10, Some(GOAL_52_00), None))
            .expect("a goal card with a goal to move")
            .clone();

        let again = goal_card(10, Some(accepted.goal_sec), Some(accepted.from.clone()));
        assert!(goal_update(&again).is_none());
        assert!(!again.writable);
        assert!(
            again
                .reason
                .starts_with("Goal 52:32 stays, 1 full week missed"),
            "{}",
            again.reason
        );

        // Still out on day 14 of the same layoff: 2% of 52:00 in all, not 1% on top of 52:32.
        let longer = single_by(
            &analyse(
                pre_break(),
                last_run() + Duration::days(15),
                daniels(),
                pre_from(),
                vec![],
                Some(accepted.goal_sec),
                Some(accepted.from.clone()),
                PlanIntent::NONE,
            ),
            |s| s.target_workout_id.is_none(),
        );
        assert_eq!(
            Some(&GoalUpdate {
                goal_sec: 3183,
                from: GoalBeforeLayoff {
                    layoff_start: layoff_start(),
                    goal_sec: GOAL_52_00,
                    layoff_last: last_run() + Duration::days(14),
                },
            }),
            goal_update(&longer)
        );
        assert!(
            longer
                .reason
                .starts_with("Goal 52:32 → 53:03, 2 full weeks missed"),
            "{}",
            longer.reason
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a goal set for an earlier layoff moves from the goal as it
    /// stands`.
    #[test]
    fn a_goal_set_for_an_earlier_layoff_moves_from_the_goal_as_it_stands() {
        let earlier = GoalBeforeLayoff::new(
            layoff_start()
                .checked_sub_months(chrono::Months::new(2))
                .expect("two months earlier"),
            3000,
        );

        let moved = GoalUpdate {
            goal_sec: 3152,
            from: GoalBeforeLayoff {
                layoff_start: layoff_start(),
                goal_sec: GOAL_52_00,
                layoff_last: gap_end(10),
            },
        };
        assert_eq!(
            Some(&moved),
            goal_update(&goal_card(
                10,
                Some(GOAL_52_00),
                Some(GoalBeforeLayoff {
                    layoff_last: layoff_start() - Duration::days(1),
                    ..earlier.clone()
                })
            ))
        );
        assert_eq!(
            Some(&moved),
            goal_update(&goal_card(10, Some(GOAL_52_00), Some(earlier)))
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a goal moved for a layoff is not moved again when a span added
    /// later makes that layoff start earlier`.
    #[test]
    fn a_goal_moved_for_a_layoff_is_not_moved_again_when_a_span_added_later_makes_that_layoff_start_earlier(
    ) {
        let accepted = goal_update(&goal_card(10, Some(GOAL_52_00), None))
            .expect("a goal card with a goal to move")
            .clone();
        // Ill since Monday 1 March, while still running on the 1st and 3rd: the layoff now runs 1–13 March, 13 days.
        let sick = vec![span(
            SpanKind::Sick,
            last_run() - Duration::days(2),
            last_run(),
            Availability::Unavailable,
        )];

        let again = single_by(
            &analyse(
                activities(10, 1),
                gap_end(10) + Duration::days(2),
                daniels(),
                pre_from(),
                sick,
                Some(accepted.goal_sec),
                Some(accepted.from.clone()),
                PlanIntent::NONE,
            ),
            |s| s.target_workout_id.is_none(),
        );

        assert!(
            again.reason.starts_with(
                "Goal 52:32 stays, 1 full week missed (13 days, Mon 1 Mar to Sat 13 Mar)"
            ),
            "{}",
            again.reason
        );
        assert!(goal_update(&again).is_none());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `past four weeks or under a full week a set goal has nothing to
    /// accept`.
    #[test]
    fn past_four_weeks_or_under_a_full_week_a_set_goal_has_nothing_to_accept() {
        let new_race = goal_card(29, Some(GOAL_52_00), None);
        assert_eq!(
            new_race.proposed_value.as_deref(),
            Some("choose a new race")
        );
        assert!(goal_update(&new_race).is_none());
        // Day 28 is still four full weeks: 52:00 × 1.04 = 54:04.8, up to 54:05.
        assert_eq!(
            goal_update(&goal_card(28, Some(GOAL_52_00), None)).map(|u| u.goal_sec),
            Some(3245)
        );

        let short = goal_card(6, Some(GOAL_52_00), None);
        assert!(
            short
                .reason
                .starts_with("Goal 52:00 stays, 0 full weeks missed"),
            "{}",
            short.reason
        );
        assert!(goal_update(&short).is_none());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with no goal there is no goal card, while the return-to-volume
    /// runs stay`.
    #[test]
    fn with_no_goal_there_is_no_goal_card_while_the_return_to_volume_runs_stay() {
        let result = analyse(
            activities(10, 3),
            d(2027, 3, 17),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );

        assert!(!result.is_empty());
        assert!(
            result.iter().all(|s| s.target_workout_id.is_some()),
            "{result:?}"
        );
        assert!(
            result
                .iter()
                .all(|s| goal_update(s).is_none() && !s.reason.contains("goal")),
            "{result:?}"
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with a goal set the goal card is still produced next to the
    /// return-to-volume runs`.
    #[test]
    fn with_a_goal_set_the_goal_card_is_still_produced_next_to_the_return_to_volume_runs() {
        let result = analyse(
            activities(10, 3),
            d(2027, 3, 17),
            daniels(),
            pre_from(),
            vec![],
            Some(GOAL_52_00),
            None,
            PlanIntent::NONE,
        );

        assert!(!targeted(&result).is_empty());
        assert_eq!(
            goal_update(&single_by(&result, |s| s.target_workout_id.is_none())).map(|u| u.goal_sec),
            Some(3152)
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with no goal and no pre-break week the one advisory says nothing
    /// of a goal`.
    #[test]
    fn with_no_goal_and_no_pre_break_week_the_one_advisory_says_nothing_of_a_goal() {
        let from = d(2027, 3, 1);
        let runs = vec![
            run(from, Some(rule_fixtures::mi(5.0))),
            run(last_run(), Some(rule_fixtures::mi(5.0))),
            run(
                gap_end(10) + Duration::days(1),
                Some(rule_fixtures::mi(5.0)),
            ),
        ];

        let card = single_by(
            &analyse(
                runs,
                d(2027, 3, 17),
                daniels(),
                from,
                vec![],
                None,
                None,
                PlanIntent::NONE,
            ),
            |_| true,
        );

        assert!(!card.reason.contains("goal"), "{}", card.reason);
        assert_eq!(
            card.proposed_value.as_deref(),
            Some("easy running only for 10 days")
        );
        assert!(card.action.is_none());
        assert!(!card.writable);
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with no pre-break week a set goal gets its own card after the
    /// advisory`.
    #[test]
    fn with_no_pre_break_week_a_set_goal_gets_its_own_card_after_the_advisory() {
        let from = d(2027, 3, 1);
        let runs = vec![
            run(from, Some(rule_fixtures::mi(5.0))),
            run(last_run(), Some(rule_fixtures::mi(5.0))),
            run(
                gap_end(10) + Duration::days(1),
                Some(rule_fixtures::mi(5.0)),
            ),
        ];

        let result = analyse(
            runs,
            d(2027, 3, 17),
            daniels(),
            from,
            vec![],
            Some(GOAL_52_00),
            None,
            PlanIntent::NONE,
        );

        assert_eq!(2, result.len());
        let first = result.first().expect("a suggestion");
        let last = result.last().expect("a suggestion");
        assert!(!first.reason.contains("goal"), "{}", first.reason);
        assert!(goal_update(first).is_none());
        assert_eq!(goal_update(last).map(|u| u.goal_sec), Some(3152));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a 5 day gap produces no rule 0 suggestion (AC 42)`.
    #[test]
    fn a_5_day_gap_produces_no_rule_0_suggestion() {
        assert!(analyse(
            activities(5, 1),
            gap_end(5) + Duration::days(2),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
        assert!(analyse(
            pre_break(),
            last_run() + Duration::days(6),
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `with no complete week before the gap, rule 0 gives exactly one
    /// advisory naming the gap (AC 43)`.
    #[test]
    fn with_no_complete_week_before_the_gap_rule_0_gives_exactly_one_advisory_naming_the_gap() {
        let from = d(2027, 3, 1);
        let result = analyse(
            vec![
                run(from, Some(rule_fixtures::mi(5.0))),
                run(last_run(), Some(rule_fixtures::mi(5.0))),
                run(
                    gap_end(10) + Duration::days(1),
                    Some(rule_fixtures::mi(5.0)),
                ),
            ],
            d(2027, 3, 17),
            daniels(),
            from,
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );

        assert_eq!(1, result.len());
        let card = single_by(&result, |_| true);
        assert!(card.target_workout_id.is_none());
        assert!(!card.writable);
        assert!(card.reason.contains("10"));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `QA-13 rule 0's caps, goal card and advisory state dates as Sat 13
    /// Mar, never ISO`.
    #[test]
    fn qa_13_rule_0_s_caps_goal_card_and_advisory_state_dates_as_sat_13_mar_never_iso() {
        // 10 days, Thu 4 to Sat 13 Mar, runs again from Sun 14 Mar; the return window runs through Tue 23 Mar.
        let today = d(2027, 3, 17);
        let capped = analyse(
            activities(10, 3),
            today,
            daniels(),
            pre_from(),
            vec![],
            Some(GOAL_52_00),
            None,
            PlanIntent::NONE,
        );
        let from = d(2027, 3, 1);
        let advisory = analyse(
            vec![
                run(from, Some(rule_fixtures::mi(5.0))),
                run(last_run(), Some(rule_fixtures::mi(5.0))),
                run(
                    gap_end(10) + Duration::days(1),
                    Some(rule_fixtures::mi(5.0)),
                ),
            ],
            today,
            daniels(),
            from,
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );
        let iso = fancy_regex::Regex::new(r"\d{4}-\d{2}-\d{2}").expect("a valid regex");

        assert!(
            targeted(&capped)
                .iter()
                .all(|s| s.reason.contains("easy running only through Tue 23 Mar")),
            "{}",
            capped.first().expect("a capped suggestion").reason
        );
        let capped_goal = single_by(&capped, |s| s.target_workout_id.is_none());
        assert!(
            capped_goal.reason.contains("Thu 4 Mar to Sat 13 Mar"),
            "{}",
            capped_goal.reason
        );
        let advisory_card = single_by(&advisory, |_| true);
        assert!(
            advisory_card.reason.contains("Thu 4 Mar to Sat 13 Mar"),
            "{}",
            advisory_card.reason
        );
        let reasons: Vec<String> = capped
            .iter()
            .chain(advisory.iter())
            .map(|s| s.reason.clone())
            .collect();
        assert!(
            reasons
                .iter()
                .all(|r| !iso.is_match(r).expect("a valid regex")),
            "{reasons:?}"
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `run-free complete weeks before the gap give the advisory, never a
    /// zero-length run (AC 43)`.
    #[test]
    fn run_free_complete_weeks_before_the_gap_give_the_advisory_never_a_zero_length_run() {
        let from = d(2027, 2, 1);
        let result = analyse(
            vec![
                run(last_run(), Some(rule_fixtures::mi(5.0))),
                run(
                    gap_end(10) + Duration::days(1),
                    Some(rule_fixtures::mi(5.0)),
                ),
            ],
            d(2027, 3, 17),
            daniels(),
            from,
            vec![],
            None,
            None,
            PlanIntent::NONE,
        );

        assert_eq!(1, result.len());
        let card = single_by(&result, |_| true);
        assert!(card.target_workout_id.is_none());
        assert!(!card.writable);
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a run with null or zero distance inside the gap does not end it
    /// (AC 44)`.
    #[test]
    fn a_run_with_null_or_zero_distance_inside_the_gap_does_not_end_it() {
        let today = d(2027, 3, 17);
        let in_gap = d(2027, 3, 8);
        let with_empty_runs = {
            let mut v = activities(10, 3);
            v.push(run(in_gap, None));
            v.push(run(in_gap + Duration::days(1), Some(0.0)));
            v
        };

        assert_eq!(
            analyse(
                activities(10, 3),
                today,
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            ),
            analyse(
                with_empty_runs.clone(),
                today,
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            )
        );
        assert!(!analyse(
            with_empty_runs,
            today,
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a Strava stub or a typed activity that is not a run inside the gap
    /// does not end it (user report 2026-12-05)`.
    #[test]
    fn a_strava_stub_or_a_typed_activity_that_is_not_a_run_inside_the_gap_does_not_end_it() {
        let today = d(2027, 3, 17);
        let in_gap = d(2027, 3, 8);
        // intervals.icu shares a Strava import as a stub: no type, name or figures.
        let stub = RunActivity {
            id: "stub".to_string(),
            start_date_local: chrono::NaiveDateTime::new(
                in_gap,
                NaiveTime::from_hms_opt(18, 0, 0).expect("a real time"),
            ),
            r#type: None,
            distance_m: None,
            moving_time_sec: None,
            elapsed_time_sec: None,
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let walk = RunActivity {
            id: "walk".to_string(),
            start_date_local: chrono::NaiveDateTime::new(
                in_gap + Duration::days(1),
                NaiveTime::from_hms_opt(9, 0, 0).expect("a real time"),
            ),
            r#type: Some("Walk".to_string()),
            distance_m: Some(rule_fixtures::mi(2.0)),
            moving_time_sec: Some(2400),
            elapsed_time_sec: Some(2400),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let with_non_runs = {
            let mut v = activities(10, 3);
            v.push(stub);
            v.push(walk);
            v
        };

        assert_eq!(
            analyse(
                activities(10, 3),
                today,
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            ),
            analyse(
                with_non_runs.clone(),
                today,
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            )
        );
        assert!(!analyse(
            with_non_runs,
            today,
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `missed days are the latest run gap together with the SICK days in
    /// or beside it, run or not, each once (§0b AC 36)`.
    #[test]
    fn missed_days_are_the_latest_run_gap_together_with_the_sick_days_in_or_beside_it_run_or_not_each_once(
    ) {
        let sick = vec![span(
            SpanKind::Sick,
            nov(24),
            nov(27),
            Availability::Unavailable,
        )];
        let no_runs_from_20th: Vec<NaiveDate> = (1..=19u32).map(nov).collect();
        let every_day: Vec<NaiveDate> = (1..=30u32).map(nov).collect();

        assert_eq!(11, missed_days(&no_runs_from_20th, sick.clone(), nov(1)));
        assert_eq!(4, missed_days(&every_day, sick.clone(), nov(1)));
        assert_eq!(
            4,
            missed_days(
                &every_day,
                vec![span(
                    SpanKind::Injured,
                    nov(24),
                    nov(27),
                    Availability::Unavailable
                )],
                nov(1)
            )
        );
        // Overlapping spans count their shared days once; today and later are not yet missed.
        let overlapping = {
            let mut v = sick;
            v.push(span(
                SpanKind::Injured,
                nov(26),
                d(2026, 12, 5),
                Availability::Unavailable,
            ));
            v
        };
        assert_eq!(7, missed_days(&every_day, overlapping, nov(1)));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a NORMAL or LIMITED SICK or INJURED span adds no missed day where
    /// runs exist, and run-free days stay missed (AC 18)`.
    #[test]
    fn a_normal_or_limited_sick_or_injured_span_adds_no_missed_day_where_runs_exist_and_run_free_days_stay_missed(
    ) {
        let every_day: Vec<NaiveDate> = (1..=30u32).map(nov).collect();
        let no_runs_from_20th: Vec<NaiveDate> = (1..=19u32).map(nov).collect();
        for kind in [SpanKind::Sick, SpanKind::Injured] {
            for availability in [Availability::Normal, Availability::Limited] {
                let spans = vec![span(kind, nov(24), nov(27), availability)];

                assert_eq!(
                    0,
                    missed_days(&every_day, spans.clone(), nov(1)),
                    "{kind:?} {availability:?}"
                );
                assert_eq!(
                    11,
                    missed_days(&no_runs_from_20th, spans, nov(1)),
                    "{kind:?} {availability:?}"
                );
            }
            assert_eq!(
                4,
                missed_days(
                    &every_day,
                    vec![span(kind, nov(24), nov(27), Availability::Unavailable)],
                    nov(1)
                )
            );
        }
        // An away period is no illness, so even an UNAVAILABLE one misses no day where runs exist (AC 38).
        assert_eq!(
            0,
            missed_days(
                &every_day,
                vec![span(
                    SpanKind::Away,
                    nov(24),
                    nov(27),
                    Availability::Unavailable
                )],
                nov(1)
            )
        );
        assert_eq!(
            11,
            missed_days(
                &no_runs_from_20th,
                vec![span(
                    SpanKind::Away,
                    nov(24),
                    nov(27),
                    Availability::Unavailable
                )],
                nov(1)
            )
        );
        // A LIMITED illness span with no running sport is unavailable, so its days are missed, run or not (AC 12).
        let mut ride_only = span(SpanKind::Sick, nov(24), nov(27), Availability::Limited);
        ride_only.can_train_sports = Some(vec!["Ride".to_string()]);
        assert_eq!(4, missed_days(&every_day, vec![ride_only], nov(1)));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a SICK span that began before the activity window counts its days
    /// from the window start (§0b AC 36)`.
    #[test]
    fn a_sick_span_that_began_before_the_activity_window_counts_its_days_from_the_window_start() {
        let long_sick = vec![span(
            SpanKind::Sick,
            d(2026, 10, 20),
            nov(8),
            Availability::Unavailable,
        )];

        let every_day: Vec<NaiveDate> = (1..=30u32).map(nov).collect();
        assert_eq!(8, missed_days(&every_day, long_sick, nov(1)));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a sick day months after an old run gap does not revive it as one
    /// layoff (§0b AC 36)`.
    #[test]
    fn a_sick_day_months_after_an_old_run_gap_does_not_revive_it_as_one_layoff() {
        // Daily runs since June but 6-11 Jul, and one SICK day on 26 Nov that was run anyway.
        let today = d(2026, 11, 30);
        let july: BTreeSet<NaiveDate> = (6..=11u32).map(|day| d(2026, 7, day)).collect();
        let sick_day = vec![span(
            SpanKind::Sick,
            nov(26),
            nov(26),
            Availability::Unavailable,
        )];

        assert!(rule0(today, &daily_runs(today, &july), sick_day.clone()).is_empty());
        let input = AnalysisInput {
            activities: daily_runs(today, &july)
                .into_iter()
                .map(|day| run(day, Some(rule_fixtures::mi(5.0))))
                .collect(),
            activities_from: d(2026, 6, 1),
            calendar_spans: sick_day,
            ..rule_fixtures::input(None, today)
        };
        assert_eq!(
            vec![1, 6],
            LayoffRule::missed_stretches(&input)
                .iter()
                .map(|s| s.days())
                .collect::<Vec<_>>()
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `two separate 3-day colds with running between them are no layoff
    /// (§0b AC 36)`.
    #[test]
    fn two_separate_3_day_colds_with_running_between_them_are_no_layoff() {
        let today = nov(28);
        let colds = vec![
            span(SpanKind::Sick, nov(10), nov(12), Availability::Unavailable),
            span(SpanKind::Sick, nov(24), nov(26), Availability::Unavailable),
        ];

        assert!(rule0(today, &daily_runs(today, &BTreeSet::new()), colds).is_empty());
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a SICK span right before a run gap makes one layoff with it
    /// (§0b AC 36)`.
    #[test]
    fn a_sick_span_right_before_a_run_gap_makes_one_layoff_with_it() {
        // SICK 20-22 Nov with runs logged, then no runs 23-25 Nov: neither alone is six days.
        let today = nov(28);
        let gap: BTreeSet<NaiveDate> = (23..=25u32).map(nov).collect();
        let sick = vec![span(
            SpanKind::Sick,
            nov(20),
            nov(22),
            Availability::Unavailable,
        )];

        let result = rule0(today, &daily_runs(today, &gap), sick.clone());

        assert!(rule0(today, &daily_runs(today, &gap), vec![]).is_empty());
        let card = single_by(&result, |_| true);
        assert!(
            card.reason.contains("(6 days, Fri 20 Nov to Wed 25 Nov)"),
            "{result:?}"
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a HOLIDAY span adds no missed days (§0b AC 38)`.
    #[test]
    fn a_holiday_span_adds_no_missed_days() {
        let holiday = vec![span(
            SpanKind::Holiday,
            nov(24),
            nov(27),
            Availability::Unavailable,
        )];

        let every_day: Vec<NaiveDate> = (1..=30u32).map(nov).collect();
        let no_runs_from_20th: Vec<NaiveDate> = (1..=19u32).map(nov).collect();
        assert_eq!(0, missed_days(&every_day, holiday.clone(), nov(1)));
        assert_eq!(11, missed_days(&no_runs_from_20th, holiday, nov(1)));
        let today = d(2027, 3, 17);
        let away_and_running = analyse(
            activities(10, 3),
            today,
            daniels(),
            pre_from(),
            vec![span(
                SpanKind::Holiday,
                last_run() - Duration::days(20),
                last_run(),
                Availability::Unavailable,
            )],
            None,
            None,
            PlanIntent::NONE,
        );
        assert_eq!(
            analyse(
                activities(10, 3),
                today,
                daniels(),
                pre_from(),
                vec![],
                None,
                None,
                PlanIntent::NONE,
            ),
            away_and_running
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `eight SICK days with runs recorded on them start a return window
    /// after the span (§0b AC 36)`.
    #[test]
    fn eight_sick_days_with_runs_recorded_on_them_start_a_return_window_after_the_span() {
        // Runs every Monday, Wednesday, Friday and Sunday through 03-17, never six days apart, and on
        // Tuesday 03-16 after the span; SICK 03-08 to 03-15.
        let today = d(2027, 3, 17);
        let runs = runs_up_to(today, false);
        let day_after = run(d(2027, 3, 16), Some(rule_fixtures::mi(5.0)));
        let sick = vec![span(
            SpanKind::Sick,
            d(2027, 3, 8),
            d(2027, 3, 15),
            Availability::Unavailable,
        )];

        let with_day_after = {
            let mut v = runs.clone();
            v.push(day_after);
            v
        };
        let result = analyse(
            with_day_after.clone(),
            today,
            daniels(),
            pre_from(),
            sick.clone(),
            None,
            None,
            PlanIntent::NONE,
        );

        assert!(analyse(
            with_day_after,
            today,
            daniels(),
            pre_from(),
            vec![],
            None,
            None,
            PlanIntent::NONE,
        )
        .is_empty());
        // The window runs 03-16 to 03-23; from today, 03-17, that is workouts 16 to 22.
        assert_eq!((16..=22).collect::<Vec<i64>>(), ids(&result));
        assert!(targeted(&result)
            .iter()
            .all(|s| s.reason.contains("Back from 8 missed days")));
        // Without the 03-16 run that rest day is missed too, so the layoff is 9 days with a window to 03-25.
        let rest_after = analyse(
            runs,
            today,
            daniels(),
            pre_from(),
            sick,
            None,
            None,
            PlanIntent::NONE,
        );
        assert_eq!((16..=24).collect::<Vec<i64>>(), ids(&rest_after));
        assert!(targeted(&rest_after)
            .iter()
            .all(|s| s.reason.contains("Back from 9 missed days")));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `a plan realigned around the layoff, recorded as away, gets only
    /// the goal card it would get without (AC 235)`.
    #[test]
    fn a_plan_realigned_around_the_layoff_recorded_as_away_gets_only_the_goal_card_it_would_get_without(
    ) {
        let today = d(2027, 3, 17);
        let layoff = DateStretch::new(layoff_start(), gap_end(10));
        let without = analyse(
            activities(10, 3),
            today,
            daniels(),
            pre_from(),
            vec![],
            Some(GOAL_52_00),
            None,
            PlanIntent::NONE,
        );
        assert!(!targeted(&without).is_empty());

        let realigned = PlanIntent {
            away_stretches: vec![layoff],
            realigned_layoff: Some(layoff),
            ..PlanIntent::NONE
        };
        assert_eq!(
            vec![single_by(&without, |s| s.target_workout_id.is_none())],
            analyse(
                activities(10, 3),
                today,
                daniels(),
                pre_from(),
                vec![],
                Some(GOAL_52_00),
                None,
                realigned
            )
        );

        // Realigned around another layoff, this one's runs are still capped.
        let other = DateStretch::new(layoff_start() - Duration::days(1), gap_end(10));
        assert_eq!(
            without,
            analyse(
                activities(10, 3),
                today,
                daniels(),
                pre_from(),
                vec![],
                Some(GOAL_52_00),
                None,
                PlanIntent {
                    realigned_layoff: Some(other),
                    ..PlanIntent::NONE
                }
            )
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `QA-7 a recovery plan's run-free first days and its rest days,
    /// followed by runs that were done, are not missed`.
    #[test]
    fn qa_7_a_recovery_plans_run_free_first_days_and_its_rest_days_followed_by_runs_that_were_done_are_not_missed(
    ) {
        // The race was the last pre-break run, Wed 3 Mar; the recovery plan starts Thu 4 Mar, runs
        // nothing for 6 days, then Wed 10, Fri 12 and Mon 15. Its runs so far were done, today Sat 13
        // Mar: 4 to 9 Mar and Thu 11 are its rest.
        let march = |day: u32| d(2027, 3, day);
        let plan = applied(march(4), vec![march(10), march(12), march(15)]);
        let done = {
            let mut v = pre_break();
            v.push(run(march(10), Some(rule_fixtures::mi(5.0))));
            v.push(run(march(12), Some(rule_fixtures::mi(5.0))));
            v
        };

        let reasons: Vec<String> = analyse_applied(&plan, done.clone(), march(13), Revisable::Yes)
            .iter()
            .map(|s| s.reason.clone())
            .collect();
        assert!(reasons.is_empty(), "{reasons:?}");
        // A plan not built here, or not applied, gets no such reading: 4 to 9 Mar are 6 missed days.
        assert!(
            analyse_applied(&plan, done, march(13), Revisable::NotBuiltHere)
                .iter()
                .any(|s| s.reason.contains("Back from 6 missed days"))
        );
    }

    /// Mirrors `LayoffRuleTest.kt`'s `batch A COR-5 a Post-race plan starting days after its race keeps
    /// the days since the race as rest`.
    #[test]
    fn batch_a_cor_5_a_post_race_plan_starting_days_after_its_race_keeps_the_days_since_the_race_as_rest(
    ) {
        // The race was the last pre-break run, Wed 3 Mar; the recovery plan starts a week later, Wed 10
        // Mar, running Wed 10, Fri 12 and Mon 15, and the athlete ran nothing from 4 to 9 Mar, as the
        // recovery says.
        let march = |day: u32| d(2027, 3, day);
        let plan = applied(march(10), vec![march(10), march(12), march(15)]);
        let done = {
            let mut v = pre_break();
            v.push(run(march(10), Some(rule_fixtures::mi(5.0))));
            v.push(run(march(12), Some(rule_fixtures::mi(5.0))));
            v
        };
        let recovery = PlanIntent {
            plan_type: PlanType::PostRace,
            recovery_from: Some(march(3)),
            ..PlanIntent::NONE
        };
        let analyse_with = |intent: PlanIntent| {
            let input = AnalysisInput {
                activities: done.clone(),
                activities_from: pre_from(),
                runs_per_week: 4,
                revisable: Revisable::Yes,
                plan_intent: intent,
                ..rule_fixtures::input(Some(plan.clone()), march(13))
            };
            rules_engine::analyse(&input)
                .into_iter()
                .filter(|s| s.rule_id == RuleIds::rule(0))
                .collect::<Vec<_>>()
        };

        let reasons: Vec<String> = analyse_with(recovery)
            .iter()
            .map(|s| s.reason.clone())
            .collect();
        assert!(reasons.is_empty(), "{reasons:?}");
        // Without the race day, the 6 days before the plan's first day are missed.
        assert!(analyse_with(PlanIntent {
            plan_type: PlanType::PostRace,
            ..PlanIntent::NONE
        })
        .iter()
        .any(|s| s.reason.contains("Back from 6 missed days")));
    }

    /// Mirrors `LayoffRuleTest.kt`'s `QA-7 a planned run not done leaves the rest days beside it missed,
    /// so a real layoff counts in full`.
    #[test]
    fn qa_7_a_planned_run_not_done_leaves_the_rest_days_beside_it_missed_so_a_real_layoff_counts_in_full(
    ) {
        // A plan running Wed 3, Thu 11, Sat 13 and Mon 15 Mar: 4 to 10 Mar are rest, then Thu 11's run
        // is skipped.
        let march = |day: u32| d(2027, 3, day);
        let plan = applied(march(1), vec![march(3), march(11), march(13), march(15)]);

        // Thu 11 done: 4 to 10 Mar and Fri 12 are kept rest, so there is no layoff.
        let with_thu_11 = {
            let mut v = pre_break();
            v.push(run(march(11), Some(rule_fixtures::mi(5.0))));
            v
        };
        let done_reasons: Vec<String> =
            analyse_applied(&plan, with_thu_11, march(13), Revisable::Yes)
                .iter()
                .map(|s| s.reason.clone())
                .collect();
        assert!(done_reasons.is_empty(), "{done_reasons:?}");
        // Thu 11 skipped: 4 to 12 Mar, 9 days, all missed.
        let layoff = analyse_applied(&plan, pre_break(), march(13), Revisable::Yes);
        assert!(
            !targeted(&layoff).is_empty()
                && layoff
                    .iter()
                    .all(|s| s.reason.contains("Back from 9 missed days")),
            "{:?}",
            layoff.iter().map(|s| s.reason.clone()).collect::<Vec<_>>()
        );
    }
}
