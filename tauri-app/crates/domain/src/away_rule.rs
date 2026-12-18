//! The Away card — rules/AwayRule.kt.
//!
//! One for each away stretch, from the athlete's away periods and UNAVAILABLE calendar spans, that the
//! analysed plan was not built around (its record lists none with the same first and last day) and that
//! still changes a workout from its first changeable day, today, or tomorrow once today's run is done
//! (AnalysisInput.firstChangeableDay, REQUEST 14). It removes the stretch's workouts from that day, turns
//! those in its return window into one easy step each, moves a removed long run or session onto an easy run
//! of its week where the plan allows it, and moves a set goal. The race is never touched, nor is anything
//! dated before that day.
//!
//! Kotlin's generic private `cards` is split into [`resolve`], which does the shared resolution and
//! returns the stretches with the [`Away`] they belong to, and the two public entry points, which map a
//! card or a revision over them; the behaviour is identical.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availabilities;
use crate::calendar_math;
use crate::calendar_span::CalendarSpan;
use crate::classified_workout::ClassifiedWorkout;
use crate::date_format;
use crate::date_stretch::{days_between_long, DateStretch};
use crate::english_date_format;
use crate::goal_before_layoff::GoalUpdate;
use crate::goal_move;
use crate::graded_return::{self, ReturnWindow};
use crate::hard_days::{self, WorkoutKind};
use crate::hard_days_spacing::hard_days_next_to;
use crate::layoff_rule::LayoffRule;
use crate::plan_availability::PlanAvailability;
use crate::plan_deviations::PlanDeviations;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule;
use crate::quality_rules::QualityRules;
use crate::revision_op::RevisionOp;
use crate::rule::Rule;
use crate::rule_draft::{self, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::suggestion_action::SuggestionAction;
use crate::suggestion_diff::PlanDiffLine;
use crate::time_format::count_of;
use crate::volume_format::format_volume;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_classifier;
use crate::workout_model::{StepNode, Zone};

/// The Away card (SPEC AC 61–68, 76–79, 83, 208–210, 214, 216).
pub struct AwayRule;

impl AwayRule {
    /// The Away cards for `input`.
    pub fn drafts(input: &AnalysisInput) -> Vec<RuleDraft> {
        match resolve(input) {
            None => Vec::new(),
            Some((stretches, away)) => stretches
                .into_iter()
                .filter_map(|stretch| away.card(stretch))
                .collect(),
        }
    }

    /// Every workout the Away cards of `input` change, as accepting them all would (SPEC AC 229): a
    /// realigned plan's shifted workouts follow the away rules so.
    pub fn changes(input: &AnalysisInput) -> Vec<AwayChange> {
        match resolve(input) {
            None => Vec::new(),
            Some((stretches, away)) => stretches
                .into_iter()
                .filter_map(|stretch| away.revision(stretch))
                .flat_map(|revision| revision.changes)
                .collect(),
        }
    }
}

/// V_pre for `stretch` from `plan`'s planned weeks (SPEC AC 35, 66, 135): the volume of the last full plan
/// week ending before it that is none of the `held_weeks`, a down week standing for the week it replaced as
/// `intent` stores it; None with none.
pub fn planned_v_pre(
    plan: &AnalysedPlan,
    intent: &PlanIntent,
    held_weeks: &BTreeSet<i32>,
    stretch: DateStretch,
) -> Option<f64> {
    let mut volumes = BTreeMap::new();
    for week in plan.lead_in_weeks()..plan.week_count() {
        let volume = intent
            .replaced_volumes
            .get(&week)
            .copied()
            .unwrap_or_else(|| plan.week_volume(week));
        volumes.insert(week, volume);
    }
    let start = plan
        .folder
        .start_date
        .expect("a plan folder has a start date");
    graded_return::v_pre(
        &volumes,
        calendar_math::week_index_from(start, stretch.first),
        held_weeks,
    )
}

/// A workout an Away card changes: removed when `replacement` is None, else rewritten in place as
/// `replacement`, whose text Accept writes as `written`; None when it cannot be written, which leaves the
/// card advisory.
#[derive(Debug, Clone, PartialEq)]
pub struct AwayChange {
    pub workout: ClassifiedWorkout,
    pub replacement: Option<PlanWorkout>,
    pub written: Option<String>,
}

/// The workouts an Away card changes, in date order, after its stretch with return `window` from `v_pre`,
/// `moved` of them moved.
struct AwayRevision {
    changes: Vec<AwayChange>,
    window: Option<ReturnWindow>,
    v_pre: Option<f64>,
    moved: i32,
}

/// The shared resolution behind [`AwayRule::drafts`] and [`AwayRule::changes`]: the away stretches that
/// still change something, with the [`Away`] that builds their cards. None when there is no plan, no folder
/// start, no workouts or no restricting span.
fn resolve<'a>(input: &'a AnalysisInput) -> Option<(Vec<DateStretch>, Away<'a>)> {
    let plan = input.plan.as_ref()?;
    let start = plan.folder.start_date?;
    // A NORMAL span has no planning effect (SPEC AC 83).
    let spans: Vec<CalendarSpan> = input
        .calendar_spans
        .iter()
        .filter(|span| span.restricts())
        .cloned()
        .collect();
    if plan.workouts.is_empty() || spans.is_empty() {
        return None;
    }
    let availability = PlanAvailability {
        days: availabilities::resolve_range(
            &spans,
            spans
                .iter()
                .map(|span| span.first)
                .min()
                .expect("non-empty spans"),
            spans
                .iter()
                .map(|span| span.last)
                .max()
                .expect("non-empty spans"),
        )
        .into_iter()
        .collect(),
        ..PlanAvailability::default()
    };
    let recorded = &input.plan_intent;
    let mut away_stretches = availability.away_stretches();
    away_stretches.extend(recorded.away_stretches.iter().copied());
    dedup(&mut away_stretches);
    let mut limited_stretches = availability.limited_stretches();
    limited_stretches.extend(recorded.limited_stretches.iter().copied());
    let held = PlanIntent {
        away_stretches,
        limited_stretches,
        ..PlanIntent::default()
    };
    let away = Away::new(input, plan, start, held);
    let stretches = availability
        .away_stretches()
        .into_iter()
        .filter(|stretch| {
            stretch.last >= input.first_changeable_day()
                && !recorded.away_stretches.contains(stretch)
        })
        .collect();
    Some((stretches, away))
}

/// Kotlin's `distinct()`: the first of each equal element, in order.
fn dedup(stretches: &mut Vec<DateStretch>) {
    let mut seen: Vec<DateStretch> = Vec::new();
    stretches.retain(|stretch| {
        if seen.contains(stretch) {
            false
        } else {
            seen.push(*stretch);
            true
        }
    });
}

/// The Away cards of `input`'s `plan`, around the time away `held`: every away stretch resolved now or
/// recorded on the plan, and every limited one, which no move lands on and V_pre leaves out (SPEC AC 35,
/// 67).
struct Away<'a> {
    input: &'a AnalysisInput,
    plan: &'a AnalysedPlan,
    held: PlanIntent,
    windows: Vec<ReturnWindow>,
    held_weeks: BTreeSet<i32>,
    /// The workouts whose accepted unavailable or limited day applies: no card removes, changes or moves
    /// onto them (move SPEC AC 123, 124).
    acknowledged: BTreeSet<i64>,
}

impl<'a> Away<'a> {
    fn new(
        input: &'a AnalysisInput,
        plan: &'a AnalysedPlan,
        start: NaiveDate,
        held: PlanIntent,
    ) -> Away<'a> {
        let windows = held.return_windows(plan.requested_start_date);
        let held_weeks = held.held_week_indexes(start, plan.requested_start_date);
        let live = PlanDeviations::live(&input.accepted_deviations, plan);
        let acknowledged: BTreeSet<i64> = plan
            .workouts
            .iter()
            .filter(|workout| {
                PlanDeviations::acknowledges(
                    &live,
                    &Rule::Away,
                    Some(workout.workout.id),
                    Some(workout.date),
                    None,
                )
            })
            .map(|workout| workout.workout.id)
            .collect();
        Away {
            input,
            plan,
            held,
            windows,
            held_weeks,
            acknowledged,
        }
    }

    /// What `stretch`'s card changes; None when it changes nothing.
    fn revision(&self, stretch: DateStretch) -> Option<AwayRevision> {
        let upcoming: Vec<&ClassifiedWorkout> = self
            .plan
            .workouts
            .iter()
            .filter(|workout| {
                workout.date >= self.input.first_changeable_day()
                    && workout.kind != WorkoutKind::Race
                    && !self.acknowledged.contains(&workout.workout.id)
            })
            .collect();
        let removed: Vec<&ClassifiedWorkout> = upcoming
            .iter()
            .copied()
            .filter(|workout| workout.date >= stretch.first && workout.date <= stretch.last)
            .collect();
        let mut changes: BTreeMap<i64, AwayChange> = BTreeMap::new();
        for workout in removed.iter().copied() {
            changes.insert(
                workout.workout.id,
                AwayChange {
                    workout: workout.clone(),
                    replacement: None,
                    written: None,
                },
            );
        }
        let window = graded_return::window(stretch);
        let v_pre = self.v_pre(stretch);
        if let Some(window) = window {
            for workout in upcoming.iter().copied().filter(|w| window.covers(w.date)) {
                if let Some(change) = self.returned(workout, window, v_pre) {
                    changes.insert(workout.workout.id, change);
                }
            }
        }
        if changes.is_empty() {
            return None;
        }
        let mut moved = 0;
        for workout in removed
            .iter()
            .copied()
            .filter(|w| w.kind == WorkoutKind::Long || w.kind == WorkoutKind::Quality)
        {
            if self.move_workout(workout, &mut changes) {
                moved += 1;
            }
        }
        let mut sorted: Vec<AwayChange> = changes.into_values().collect();
        sorted.sort_by(|a, b| {
            a.workout
                .date
                .cmp(&b.workout.date)
                .then(a.workout.workout.id.cmp(&b.workout.workout.id))
        });
        Some(AwayRevision {
            changes: sorted,
            window,
            v_pre,
            moved,
        })
    }

    /// `stretch`'s card; None when it changes nothing.
    fn card(&self, stretch: DateStretch) -> Option<RuleDraft> {
        let revision = self.revision(stretch)?;
        let AwayRevision {
            changes: sorted,
            window,
            v_pre,
            moved,
        } = revision;
        let goal = self.goal_move(stretch);
        // A return running into the peak or taper suggests a later race, or realigning the plan to the
        // race (AC 77), where the plan is realigned at all (the analysis sets its realign input only then).
        let window_slice: Vec<ReturnWindow> = window.iter().cloned().collect();
        let later_race = if self.input.plan_intent.plan_type.has_race() {
            self.input.race_date.and_then(|race| {
                crate::later_race_note::LaterRaceNote::for_race(
                    race,
                    self.input.plan_intent.peak_weeks_before_race(),
                    &window_slice,
                )
            })
        } else {
            None
        };
        // The stretch and the workouts it changes as they read now, so a rejected card returns only when
        // one changes (AC 78).
        let mut compared_values = vec![stretch.first.to_string(), stretch.last.to_string()];
        for change in &sorted {
            compared_values.push(change.workout.workout.id.to_string());
            compared_values.push(change.workout.workout.name.clone());
            compared_values.push(
                change
                    .workout
                    .workout
                    .description
                    .clone()
                    .unwrap_or_default(),
            );
        }
        let ops: Vec<RevisionOp> = sorted.iter().map(op).collect();
        let notes: Vec<String> = goal.as_ref().map(|g| vec![g.0.clone()]).unwrap_or_default();
        let action = SuggestionAction::ReviseForAway {
            stretch,
            ops,
            goal: goal.as_ref().and_then(|g| g.1.clone()),
            later_race: later_race.clone(),
            realign_offered: later_race.is_some() && self.input.realign_input.is_some(),
        };
        let plan_diff: Vec<PlanDiffLine> = sorted
            .iter()
            .map(|change| PlanDiffLine {
                label: date_format::format_display_date(change.workout.date),
                now: change.workout.workout.name.clone(),
                proposed: change.replacement.as_ref().map(|r| r.name.clone()),
            })
            .collect();
        let encodable = sorted
            .iter()
            .all(|change| change.replacement.is_none() || change.written.is_some());
        let reason = self.reason(stretch, window, v_pre, moved);
        let mut draft = RuleDraft::new(
            RuleIds::AWAY,
            &reason,
            LayoffRule::CITATION,
            None,
            None,
            None,
            None,
            None,
            compared_values,
        );
        draft.action = Some(action);
        draft.plan_diff = plan_diff;
        draft.notes = notes;
        draft.encodable = encodable;
        Some(draft)
    }

    /// `workout` in the return `window` as one easy step at its own volume, capped after a stretch of 6 days
    /// or more by the graded return from `v_pre` (SPEC AC 65, 66); None when it already is no more than
    /// that, or has no steps or easy pace to write it with.
    fn returned(
        &self,
        workout: &ClassifiedWorkout,
        window: ReturnWindow,
        v_pre: Option<f64>,
    ) -> Option<AwayChange> {
        let doc = workout.workout.doc.as_ref()?;
        let steps = &doc.steps;
        let pace = rule_draft::own_easy_pace(self.plan, workout)?;
        // Without a V_pre or with one too small to give a whole unit there is nothing to cap to; the run
        // keeps its volume.
        let cap = v_pre
            .and_then(|v_pre| {
                graded_return::cap(
                    &window,
                    workout.date,
                    v_pre,
                    self.input.runs_per_week,
                    self.plan.method.volume_unit(),
                    self.plan.distance_unit,
                )
            })
            .filter(|cap| *cap > 0)
            .map(|cap| {
                cap as f64
                    * progression_rule::rounding_unit(
                        self.plan.method.volume_unit(),
                        self.plan.distance_unit,
                    )
            });
        let volume = cap
            .map(|cap| workout.volume.min(cap))
            .unwrap_or(workout.volume);
        let single = if steps.len() == 1 {
            match &steps[0] {
                StepNode::Leaf(leaf) => Some(leaf),
                _ => None,
            }
        } else {
            None
        };
        if workout.kind == WorkoutKind::Easy {
            if let Some(single) = single {
                if workout_classifier::leaf_zone(single) == Zone::E
                    && workout.volume <= volume + VOLUME_EPSILON
                {
                    return None;
                }
            }
        }
        Some(self.rewritten(
            workout,
            vec![StepNode::Leaf(rule_draft::easy_leaf_at_pace(
                self.plan,
                volume,
                Some(pace),
            ))],
        ))
    }

    /// `workout` with `after` as its steps, edited as the engine edits any workout
    /// ([`rules_engine::edited_plan_workout`]).
    fn rewritten(&self, workout: &ClassifiedWorkout, after: Vec<StepNode>) -> AwayChange {
        let (replacement, written) = rules_engine::edited_plan_workout(
            workout,
            &after,
            &self.plan.method,
            self.plan.distance_unit,
        );
        AwayChange {
            workout: workout.clone(),
            replacement: Some(replacement),
            written,
        }
    }

    /// V_pre for `stretch` (SPEC AC 35, 66): the planned volume of the last full plan week ending before it
    /// that holds no away, limited or return-window day, a down week standing for the week it replaced as the
    /// plan's intent stores it; else the plan's basis current volume, the athlete's for a plan without one.
    fn v_pre(&self, stretch: DateStretch) -> Option<f64> {
        planned_v_pre(
            self.plan,
            &self.input.plan_intent,
            &self.held_weeks,
            stretch,
        )
        .or(self
            .input
            .plan_basis
            .as_ref()
            .and_then(|basis| basis.current_volume))
        .or(self.input.athlete_basis.current_volume)
    }

    /// Moves the removed long run or session `moved` onto the easy run nearest it in its Mon–Sun week, the
    /// earlier on a tie, dated from the first changeable day, unchanged by the card and on no away, limited
    /// or return-window day, when the plan still [`fits`](Self::fits) with it there (SPEC AC 67, 68); whether
    /// it moved.
    fn move_workout(
        &self,
        moved: &ClassifiedWorkout,
        changes: &mut BTreeMap<i64, AwayChange>,
    ) -> bool {
        let week = calendar_math::monday_on_or_before(moved.date);
        let target = self
            .plan
            .workouts
            .iter()
            .filter(|workout| {
                workout.date >= self.input.first_changeable_day()
                    && calendar_math::monday_on_or_before(workout.date) == week
                    && workout.kind == WorkoutKind::Easy
                    && !changes.contains_key(&workout.workout.id)
                    && !self.acknowledged.contains(&workout.workout.id)
                    && !self.blocked(workout.date)
            })
            .min_by(|a, b| {
                days_between_long(moved.date, a.date)
                    .abs()
                    .cmp(&days_between_long(moved.date, b.date).abs())
                    .then(a.date.cmp(&b.date))
            });
        let Some(target) = target else {
            return false;
        };
        // The moved workout is written as it reads: its own text, else its steps encoded
        // (rules_engine::snapshot).
        let text = rules_engine::snapshot(&moved.workout).text;
        let text = if text.trim().is_empty() {
            None
        } else {
            Some(text)
        };
        let replacement = PlanWorkout {
            name: moved.workout.name.clone(),
            description: moved.workout.description.clone(),
            doc: moved.workout.doc.clone(),
            ..target.workout.clone()
        };
        let change = AwayChange {
            workout: target.clone(),
            replacement: Some(replacement),
            written: text,
        };
        let mut candidate = changes.clone();
        candidate.insert(target.workout.id, change.clone());
        if !self.fits(moved.kind, target.workout.id, &candidate) {
            return false;
        }
        changes.insert(target.workout.id, change);
        true
    }

    /// Whether `date` is away, limited or in a return window, where no workout moves (SPEC AC 67).
    fn blocked(&self, date: NaiveDate) -> bool {
        self.held
            .away_stretches
            .iter()
            .chain(self.held.limited_stretches.iter())
            .any(|stretch| date >= stretch.first && date <= stretch.last)
            || self.windows.iter().any(|window| window.covers(date))
    }

    /// Whether the plan with every one of `changes` applied keeps, for the `kind` of workout moved to
    /// `target_id` (SPEC AC 68): its week's long-run share within the method's exceptions, every session of
    /// its week within the per-session caps, no long run or session the day before or after it, and the
    /// method's taper windows before the race.
    fn fits(&self, kind: WorkoutKind, target_id: i64, changes: &BTreeMap<i64, AwayChange>) -> bool {
        let workouts: Vec<PlanWorkout> = self
            .plan
            .workouts
            .iter()
            .filter_map(|workout| match changes.get(&workout.workout.id) {
                None => Some(workout.workout.clone()),
                Some(change) => change.replacement.clone(),
            })
            .collect();
        let revised = workout_classifier::classify(
            &self.plan.folder,
            &workouts,
            &self.plan.method,
            self.input.race_date,
            &self.plan.paces,
            self.plan.requested_start_date,
            self.plan.external,
            self.plan.distance_unit,
            self.plan.walks_counted,
        );
        let placed = revised
            .workouts
            .iter()
            .find(|workout| workout.workout.id == target_id)
            .expect("the placed workout is in the revised plan");
        let share = !workout_classifier::judged_long_run_weeks(&revised, &self.input.plan_intent)
            .contains(&placed.week_index);
        let caps = revised
            .week(placed.week_index)
            .iter()
            .filter(|workout| workout.kind == WorkoutKind::Quality)
            .all(|workout| QualityRules::within_caps(&revised, workout));
        let spaced = !revised
            .workouts
            .iter()
            .any(|workout| hard_days_next_to(placed, workout));
        let tapered = match self.input.race_date {
            Some(race) => !hard_days::in_race_window(
                &self.plan.method,
                kind,
                placed.date,
                race,
                self.input.plan_intent.race_week.as_ref(),
            ),
            None => true,
        };
        share && caps && spaced && tapered
    }

    /// The goal line and the goal it moves to for a Race plan with a goal, when `stretch` is a layoff before
    /// race day (SPEC AC 214, 216): rule 0's line from the goal before the layoff it overlaps, if one moved
    /// it; a stretch over 28 days asks for a new race and moves nothing.
    fn goal_move(&self, stretch: DateStretch) -> Option<(String, Option<GoalUpdate>)> {
        let goal = self.input.goal_time_sec?;
        let race = self.input.race_date?;
        if !self.input.plan_intent.plan_type.has_race()
            || stretch.days() < graded_return::LAYOFF_MIN_DAYS
            || stretch.first >= race
        {
            return None;
        }
        let (line, update) =
            goal_move::for_stretch(goal, self.input.goal_before_layoff.clone(), stretch);
        Some((line.text, update))
    }

    fn reason(
        &self,
        stretch: DateStretch,
        window: Option<ReturnWindow>,
        v_pre: Option<f64>,
        moved: i32,
    ) -> String {
        let days = count_of(stretch.days() as i64, "day");
        let moves = if moved > 0 {
            "; a long run or session moves to an easy day of its week"
        } else {
            ""
        };
        let shares: Vec<f64> = window
            .map(|window| {
                let mut shares = Vec::new();
                let mut date = window.first();
                while date <= window.last() {
                    if let Some(share) = graded_return::share(&window, date) {
                        if !shares.contains(&share) {
                            shares.push(share);
                        }
                    }
                    date += Duration::days(1);
                }
                shares
            })
            .unwrap_or_default();
        let back = match window {
            None => String::new(),
            Some(window) => match v_pre {
                None => format!(
                    "; runs in the {} days after are easy only",
                    window.stretch.days()
                ),
                Some(v_pre) if !shares.is_empty() => {
                    let shares_text: Vec<String> = shares
                        .iter()
                        .map(|share| format!("{}%", rule_draft::whole_percent(*share)))
                        .collect();
                    format!(
                        "; runs in the {} days after are easy only, each at most {} of the {} pre-away week over {} runs",
                        window.stretch.days(),
                        shares_text.join(" then "),
                        format_volume(&self.plan.method, v_pre, self.plan.distance_unit),
                        self.input.runs_per_week
                    )
                }
                Some(_) => format!(
                    "; runs in the {} days after are easy only",
                    window.stretch.days()
                ),
            },
        };
        format!(
            "Away {} – {} ({}): its workouts from {} on are removed{}{}.",
            english_date_format::format_english_day_month(stretch.first),
            english_date_format::format_english_day_month(stretch.last),
            days,
            if self.input.first_changeable_day() == self.input.today {
                "today"
            } else {
                "tomorrow"
            },
            moves,
            back
        )
    }
}

/// What a revised plan does to a changed workout (SPEC AC 63–67). An advisory card's replacement is never
/// written, so it carries the text the card previews.
fn op(change: &AwayChange) -> RevisionOp {
    let id = change.workout.workout.id;
    match &change.replacement {
        Some(replacement) => RevisionOp::Replace {
            workout_id: id,
            name: replacement.name.clone(),
            description: change
                .written
                .clone()
                .unwrap_or_else(|| replacement.description.clone().unwrap_or_default()),
        },
        None => RevisionOp::Remove { workout_id: id },
    }
}
