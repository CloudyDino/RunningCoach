//! §6 rule 0: after six or more days missed, rebuild with easy running — rules/LayoffRule.kt.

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
                .sum::<f64>()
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
    use crate::folder_snapshot::FolderSnapshot;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::run_activity::RunActivity;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_classifier;
    use crate::workout_model::DistanceUnit;
    use chrono::NaiveTime;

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
}
